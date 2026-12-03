package eu.sia.pagopa

import akka.actor.{ActorSystem, Props}
import akka.testkit.TestActorRef
import com.azure.storage.blob.{BlobAsyncClient, BlobClientBuilder}
import com.azure.storage.blob.options.BlobParallelUploadOptions
import com.typesafe.config.ConfigFactory
import eu.sia.pagopa.common.json.model.FdREventToHistory
import eu.sia.pagopa.common.repo.Repositories
import eu.sia.pagopa.common.util.Constant
import eu.sia.pagopa.config.actor.FdRMetadataActor
import eu.sia.pagopa.common.repo.re.model.Fdr1Metadata
import org.mockito.{ArgumentCaptor, MockedConstruction, Mockito}
import org.mockito.ArgumentMatchers.{any, anyString}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import com.azure.core.http.rest.Response
import com.azure.storage.blob.models.BlockBlobItem
import scalaxbmodel.nodoperpsp.NodoInviaFlussoRendicontazione

import java.time.{Instant, LocalDateTime}
import java.time.temporal.ChronoUnit
import scala.jdk.CollectionConverters._
import eu.sia.pagopa.common.message.BlobBodyRef
import reactor.core.publisher.{Mono, Sinks}
import scala.concurrent.{Await, Future}
import scala.concurrent.duration._
import eu.sia.pagopa.common.repo.re.MongoRepository
import org.mongodb.scala.result.InsertOneResult
import akka.stream.Materializer
import org.scalatest.concurrent.Eventually
import org.scalatest.time.{Millis, Seconds, Span}

class FdRMetadataActorUnitTests
  extends AnyWordSpec
    with Matchers
    with BeforeAndAfterAll
    with Eventually {

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(
      timeout = Span(5, Seconds),
      interval = Span(50, Millis)
    )


  private implicit val system: ActorSystem = ActorSystem(
    "FdRMetadataActorTest",
    ConfigFactory.parseString("""
      fdrMetadataEnabled = true

      azure-storage-blob {
        connection-string = "fake"
        fdr1-flows-container-name = "fdr1-flows"
      }
    """).withFallback(ConfigFactory.load())
  )

  private val insertedTimestamp =
    LocalDateTime.parse("2026-11-24T10:00:00")

  private def metadata(elaborate: Boolean): Map[String, String] =
    Map(
      "elaborate" -> elaborate.toString,
      "sessionId" -> "test-session-id",
      "insertedTimestamp" -> insertedTimestamp.toString,
      "serviceIdentifier" -> Constant.FDR_VERSION
    )

  private def setMainMaterializer(): Unit = {

    val field = Main.getClass.getDeclaredField("materializer")

    field.setAccessible(true)

    field.set(Main, Materializer(system))
  }

  private def createEvent(
                           retry: Int = 0,
                           elaborate: Boolean = true
                         ): FdREventToHistory = {

    val nifr =
      Mockito.mock(classOf[NodoInviaFlussoRendicontazione])

    Mockito.when(nifr.identificativoFlusso)
      .thenReturn("test-flow-id")

    Mockito.when(nifr.identificativoPSP)
      .thenReturn("test-psp")

    Mockito.when(nifr.identificativoIntermediarioPSP)
      .thenReturn("test-broker")

    Mockito.when(nifr.identificativoCanale)
      .thenReturn("test-channel")

    Mockito.when(nifr.identificativoDominio)
      .thenReturn("test-domain")

    FdREventToHistory(
      sessionId = "test-session-id",
      nifr = nifr,
      soapRequest = "<xml>test payload</xml>",
      insertedTimestamp = insertedTimestamp,
      elaborate = elaborate,
      retry = retry
    )
  }

  private def mockBlobClientBuilder(
                                     blobClient: BlobAsyncClient
                                   ): MockedConstruction[BlobClientBuilder] = {

    Mockito.mockConstruction(
      classOf[BlobClientBuilder],
      new MockedConstruction.MockInitializer[BlobClientBuilder] {

        override def prepare(
                              builder: BlobClientBuilder,
                              context: MockedConstruction.Context
                            ): Unit = {

          Mockito.when(builder.connectionString(anyString()))
            .thenReturn(builder)

          Mockito.when(builder.blobName(anyString()))
            .thenReturn(builder)

          Mockito.when(builder.containerName(anyString()))
            .thenReturn(builder)

          Mockito.when(builder.buildAsyncClient())
            .thenReturn(blobClient)
        }
      }
    )
  }

  private def mockRepositories(): (Repositories, MongoRepository) = {

    val repositories =
      Mockito.mock(classOf[Repositories])

    val mongoRepository =
      Mockito.mock(classOf[MongoRepository])

    Mockito.when(repositories.mongoRepository)
      .thenReturn(mongoRepository)

    Mockito.when(
      mongoRepository.saveFdrMetadata(
        any(classOf[Fdr1Metadata])
      )
    ).thenReturn(
      Future.successful(
        Mockito.mock(classOf[InsertOneResult])
      )
    )

    (repositories, mongoRepository)
  }

  private def captureUploadOptions(
                                    elaborate: Boolean,
                                    uploadFails: Boolean = false,
                                    verifyResult: Option[BlobBodyRef] => Unit =
                                    result => { result.isDefined shouldBe true }
                                  ): BlobParallelUploadOptions = {

    val repositories =
      Mockito.mock(classOf[Repositories])

    val actorProps =
      Mockito.mock(classOf[ActorProps])

    val nifr =
      Mockito.mock(classOf[NodoInviaFlussoRendicontazione])

    Mockito.when(nifr.identificativoFlusso)
      .thenReturn("test-flow-id")

    val event = FdREventToHistory(
      sessionId = "test-session-id",
      nifr = nifr,
      soapRequest = "<xml>test payload</xml>",
      insertedTimestamp = insertedTimestamp,
      elaborate = elaborate,
      retry = 0
    )

    val blobClient =
      Mockito.mock(classOf[BlobAsyncClient])

    Mockito.when(blobClient.getAccountName)
      .thenReturn("test-account")

    Mockito.when(blobClient.getContainerName)
      .thenReturn("fdr1-flows")

    Mockito.when(
      blobClient.uploadWithResponse(
        any(classOf[BlobParallelUploadOptions])
      )
    ).thenReturn(
      if (uploadFails) {
        Mono.error[Response[BlockBlobItem]](
          new RuntimeException("Simulated blob upload failure")
        )
      } else {
        Mono.just(Mockito.mock(classOf[Response[BlockBlobItem]]))
      }
    )

    val construction = mockBlobClientBuilder(blobClient)

    try {
      val actorRef = TestActorRef[FdRMetadataActor](
        Props(new FdRMetadataActor(repositories, actorProps))
      )

      try {
        val actor = actorRef.underlyingActor

        val method = classOf[FdRMetadataActor]
          .getDeclaredMethod(
            "saveBlob",
            classOf[FdREventToHistory],
            classOf[ActorSystem]
          )

        method.setAccessible(true)
        val future = method.invoke(actor, event, system)
          .asInstanceOf[Future[Option[BlobBodyRef]]]

        verifyResult(Await.result(future, 5.seconds))

        val captor = ArgumentCaptor.forClass(
          classOf[BlobParallelUploadOptions]
        )

        Mockito.verify(blobClient)
          .uploadWithResponse(
            captor.capture()
          )

        captor.getValue

      } finally {
        system.stop(actorRef)
      }

    } finally {
      construction.close()
    }
  }

  "FdRMetadataActor configuration" must {

    "use the test actor system" in {

      val field = Main.getClass.getDeclaredField("materializer")
      field.setAccessible(true)

      val originalMaterializer = field.get(Main)

      try {
        setMainMaterializer()

        Main.materializer.system shouldBe system

        Main.materializer.system.settings.config
          .getBoolean("fdrMetadataEnabled") shouldBe true

      } finally {
        field.set(Main, originalMaterializer)
      }
    }
  }
  "FdRMetadataActor upload sequencing" must {

    "save metadata only after blob upload completes" in {

      val (repositories, mongoRepository) = mockRepositories()
      val actorProps = Mockito.mock(classOf[ActorProps])

      val blobClient = Mockito.mock(classOf[BlobAsyncClient])

      val uploadSink = Sinks.one[Response[BlockBlobItem]]()

      Mockito.when(blobClient.getAccountName)
        .thenReturn("test-account")

      Mockito.when(blobClient.getContainerName)
        .thenReturn("fdr1-flows")

      Mockito.when(
        blobClient.uploadWithResponse(
          any(classOf[BlobParallelUploadOptions])
        )
      ).thenReturn(uploadSink.asMono())

      val uploadResponse =
        Mockito.mock(classOf[Response[BlockBlobItem]])

      val field = Main.getClass.getDeclaredField("materializer")
      field.setAccessible(true)

      val originalMaterializer = field.get(Main)

      setMainMaterializer()

      try {
        val construction = mockBlobClientBuilder(blobClient)

        try {
          val actorRef = TestActorRef[FdRMetadataActor](
            Props(new FdRMetadataActor(repositories, actorProps))
          )

          try {
            actorRef ! createEvent()

            // Verify that the upload has started
            Mockito.verify(blobClient).uploadWithResponse(
              any(classOf[BlobParallelUploadOptions])
            )

            // MongoDB must not be called while upload is pending
            Mockito.verifyNoInteractions(mongoRepository)

            // Complete the blob upload
            uploadSink.tryEmitValue(uploadResponse) shouldBe
              Sinks.EmitResult.OK

            // Verify that metadata is saved after upload completion
            eventually {
              Mockito.verify(mongoRepository, Mockito.times(1))
                .saveFdrMetadata(any(classOf[Fdr1Metadata]))
            }

          } finally {
            system.stop(actorRef)
          }

        } finally {
          construction.close()
        }

      } finally {
        field.set(Main, originalMaterializer)
      }
    }

    "retry failed uploads up to the maximum limit without saving metadata" in {

      val (repositories, mongoRepository) = mockRepositories()
      val actorProps = Mockito.mock(classOf[ActorProps])

      val blobClient = Mockito.mock(classOf[BlobAsyncClient])

      val firstUpload = Sinks.one[Response[BlockBlobItem]]()
      val secondUpload = Sinks.one[Response[BlockBlobItem]]()
      val thirdUpload = Sinks.one[Response[BlockBlobItem]]()

      Mockito.when(
        blobClient.uploadWithResponse(
          any(classOf[BlobParallelUploadOptions])
        )
      ).thenReturn(
        firstUpload.asMono(),
        secondUpload.asMono(),
        thirdUpload.asMono()
      )

      val field = Main.getClass.getDeclaredField("materializer")
      field.setAccessible(true)

      val originalMaterializer = field.get(Main)

      setMainMaterializer()

      try {
        val construction = mockBlobClientBuilder(blobClient)

        try {
          val actorRef = TestActorRef[FdRMetadataActor](
            Props(new FdRMetadataActor(repositories, actorProps))
          )

          try {
            actorRef ! createEvent()

            // First upload attempt
            Mockito.verify(blobClient, Mockito.times(1))
              .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))

            Mockito.verifyNoInteractions(mongoRepository)

            firstUpload.tryEmitError(
              new RuntimeException("First upload failure")
            ) shouldBe Sinks.EmitResult.OK

            // Second upload attempt
            eventually {
              Mockito.verify(blobClient, Mockito.times(2))
                .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))
            }

            Mockito.verifyNoInteractions(mongoRepository)

            secondUpload.tryEmitError(
              new RuntimeException("Second upload failure")
            ) shouldBe Sinks.EmitResult.OK

            // Third upload attempt
            eventually {
              Mockito.verify(blobClient, Mockito.times(3))
                .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))
            }

            Mockito.verifyNoInteractions(mongoRepository)

            thirdUpload.tryEmitError(
              new RuntimeException("Third upload failure")
            ) shouldBe Sinks.EmitResult.OK

            // No additional upload attempts
            Mockito.verify(blobClient, Mockito.after(500).times(3))
              .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))

            Mockito.verifyNoInteractions(mongoRepository)

          } finally {
            system.stop(actorRef)
          }

        } finally {
          construction.close()
        }

      } finally {
        field.set(Main, originalMaterializer)
      }
    }

    "save metadata after a successful upload retry" in {

      val (repositories, mongoRepository) = mockRepositories()
      val actorProps = Mockito.mock(classOf[ActorProps])

      val blobClient = Mockito.mock(classOf[BlobAsyncClient])

      val firstUpload = Sinks.one[Response[BlockBlobItem]]()
      val secondUpload = Sinks.one[Response[BlockBlobItem]]()

      Mockito.when(blobClient.getAccountName)
        .thenReturn("test-account")

      Mockito.when(blobClient.getContainerName)
        .thenReturn("fdr1-flows")

      Mockito.when(
        blobClient.uploadWithResponse(
          any(classOf[BlobParallelUploadOptions])
        )
      ).thenReturn(
        firstUpload.asMono(),
        secondUpload.asMono()
      )

      val uploadResponse =
        Mockito.mock(classOf[Response[BlockBlobItem]])

      val field = Main.getClass.getDeclaredField("materializer")
      field.setAccessible(true)

      val originalMaterializer = field.get(Main)

      setMainMaterializer()

      try {
        val construction = mockBlobClientBuilder(blobClient)

        try {
          val actorRef = TestActorRef[FdRMetadataActor](
            Props(new FdRMetadataActor(repositories, actorProps))
          )

          try {
            actorRef ! createEvent()

            // First upload attempt
            Mockito.verify(blobClient, Mockito.times(1))
              .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))

            Mockito.verifyNoInteractions(mongoRepository)

            // Simulate first upload failure
            firstUpload.tryEmitError(
              new RuntimeException("Simulated first upload failure")
            ) shouldBe Sinks.EmitResult.OK

            // Verify that the actor retries the upload
            eventually {
              Mockito.verify(blobClient, Mockito.times(2))
                .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))
            }

            // MongoDB must remain untouched while retry is pending
            Mockito.verifyNoInteractions(mongoRepository)

            // Complete the second upload successfully
            secondUpload.tryEmitValue(uploadResponse) shouldBe
              Sinks.EmitResult.OK

            // Verify metadata persistence
            eventually {
              Mockito.verify(mongoRepository, Mockito.times(1))
                .saveFdrMetadata(any(classOf[Fdr1Metadata]))
            }

            // No additional upload attempts
            Mockito.verify(blobClient, Mockito.after(500).times(2))
              .uploadWithResponse(any(classOf[BlobParallelUploadOptions]))

            Mockito.verifyNoMoreInteractions(mongoRepository)

          } finally {
            system.stop(actorRef)
          }

        } finally {
          construction.close()
        }

      } finally {
        field.set(Main, originalMaterializer)
      }
    }
  }


  "FdRMetadataActor.saveBlob" must {

    "set processing tags when elaborate is true" in {

      val options = captureUploadOptions(true)
      val tags = options.getTags.asScala

      tags.size shouldBe 3
      tags("processingStatus") shouldBe "PENDING"
      tags("processingAttempt") shouldBe "0"
      tags.contains("processingUpdatedAt") shouldBe true
    }

    "not set processing tags when elaborate is false" in {

      val options = captureUploadOptions(false)

      assert(
        options.getTags == null ||
          options.getTags.isEmpty
      )
    }

    "preserve metadata when elaborate is true" in {

      val options = captureUploadOptions(true)

      options.getMetadata.asScala.toMap shouldBe metadata(true)
    }

    "preserve metadata when elaborate is false" in {

      val options = captureUploadOptions(false)

      options.getMetadata.asScala.toMap shouldBe metadata(false)
    }

    "prevent blob overwrite" in {

      Seq(true, false).foreach { elaborate =>

        val options = captureUploadOptions(elaborate)

        options.getRequestConditions.getIfNoneMatch shouldBe "*"
      }
    }

    "set processingUpdatedAt with seconds precision in UTC" in {

      val before =
        Instant.now().truncatedTo(ChronoUnit.SECONDS)

      val options = captureUploadOptions(true)

      val after =
        Instant.now().truncatedTo(ChronoUnit.SECONDS)

      val timestampValue =
        options.getTags.get("processingUpdatedAt")

      val timestamp = Instant.parse(timestampValue)

      timestamp.getNano shouldBe 0
      timestamp.isBefore(before) shouldBe false
      timestamp.isAfter(after) shouldBe false
      timestampValue.endsWith("Z") shouldBe true
    }

    "return the expected blob reference when upload succeeds" in {

      captureUploadOptions(
        elaborate = true,
        verifyResult = result => {

          result.isDefined shouldBe true

          val BlobBodyRef(account, container, filename, size) =
            result.get

          account shouldBe Some("test-account")
          container shouldBe Some("fdr1-flows")

          filename.isDefined shouldBe true
          filename.get.startsWith("test-flow-id_") shouldBe true
          filename.get.endsWith(".xml.zip") shouldBe true

          size shouldBe eu.sia.pagopa.common.util.Util
            .gzipContent("<xml>test payload</xml>".getBytes("UTF-8")).length
        }
      )
    }

    "return None when blob upload fails" in {

      captureUploadOptions(
        elaborate = true,
        uploadFails = true,
        verifyResult = result => {

          result shouldBe None
        }
      )
    }
  }

  override protected def afterAll(): Unit = {
    try {
      akka.testkit.TestKit.shutdownActorSystem(system)
    } finally {
      super.afterAll()
    }
  }
}