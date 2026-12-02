package eu.sia.pagopa.config.actor

import akka.actor.ActorSystem
import com.azure.core.util.BinaryData
import scala.concurrent.Future
import scala.jdk.FutureConverters._
import com.azure.storage.blob.BlobClientBuilder
import eu.sia.pagopa.Main.materializer.system
import eu.sia.pagopa.common.actor.BaseActor
import eu.sia.pagopa.common.json.model.FdREventToHistory
import eu.sia.pagopa.common.message.BlobBodyRef
import eu.sia.pagopa.common.repo.Repositories
import eu.sia.pagopa.common.repo.re.model.Fdr1Metadata
import eu.sia.pagopa.common.util.{Constant, Util}
import eu.sia.pagopa.ActorProps
import com.azure.storage.blob.options.BlobParallelUploadOptions
import com.azure.storage.blob.models.BlobRequestConditions
import scala.util.control.NonFatal

import scala.jdk.CollectionConverters._
import java.util.UUID
import scala.util.{Failure, Success}

final case class FdRMetadataActor(repositories: Repositories, actorProps: ActorProps) extends BaseActor {

  private def saveForHistory(event: FdREventToHistory): Unit = {
    // save on pagopaweufdrsa.fdr1flows as gzip
    // save on fdr-re.fdr1metadata
    val maxRetry = 3
    if (event.retry < maxRetry) {
      saveBlob(event, system).foreach { blobBodyRef =>

        if (blobBodyRef.isDefined) {
          log.debug(s"FdREventToHistory saving metadata ${blobBodyRef.get}")
          val fdr1Metadata = Fdr1Metadata(
            event.nifr.identificativoPSP,
            event.nifr.identificativoIntermediarioPSP,
            event.nifr.identificativoCanale,
            event.nifr.identificativoDominio,
            event.nifr.identificativoFlusso,
            event.nifr.dataOraFlusso,
            blobBodyRef,
            s"${event.nifr.identificativoPSP}${event.nifr.identificativoDominio}"
          )

          val insertFuture = repositories.mongoRepository.saveFdrMetadata(fdr1Metadata)
          insertFuture.onComplete {
            case Success(result) =>
              log.debug(s"FdR Metadata ${result} ${fdr1Metadata.getPsp()} ${fdr1Metadata.getFlowId()} saved")
              log.debug(s"FdREventToHistory metadata with sessionId ${event.sessionId} saved")
            case Failure(exception) => {
              log.error(exception, s"Problem to save on Mongo ${fdr1Metadata.getPsp()} ${fdr1Metadata.getFlowId()}")
              self.tell(event.copy(retry = (event.retry + 1)), self)
            }
          }
        } else {
          log.debug("Reschedule save fdr1-flow blob")
          self.tell(event.copy(retry = event.retry + 1), self)
        }
      }
    } else {
      log.error(s"[ALERT] FdREventToHistory with sessionId ${event.sessionId} retried more than ${maxRetry}.")
    }
  }

  private def saveBlob(event: FdREventToHistory, system: ActorSystem): Future[Option[BlobBodyRef]] = {

    val filename = s"${event.nifr.identificativoFlusso}_${UUID.randomUUID().toString}.xml.zip"

    try {
      val connectionString = system.settings.config.getString("azure-storage-blob.connection-string")
      val containerName = system.settings.config.getString("azure-storage-blob.fdr1-flows-container-name")

      val blobClient = new BlobClientBuilder()
        .connectionString(connectionString)
        .blobName(filename)
        .containerName(containerName)
        .buildAsyncClient()

      val metadata: Map[String, String] = Map(
        "elaborate" -> event.elaborate.toString,
        "sessionId" -> event.sessionId,
        "insertedTimestamp" -> event.insertedTimestamp.toString,
        "serviceIdentifier" -> Constant.FDR_VERSION
      )

      val compressedBytes: Array[Byte] =
        Util.gzipContent(event.soapRequest.getBytes("UTF-8"))

      val binaryData: BinaryData = BinaryData.fromBytes(compressedBytes)

      val options = new BlobParallelUploadOptions(binaryData)
        .setMetadata(metadata.asJava)
        .setRequestConditions(
          new BlobRequestConditions().setIfNoneMatch("*")
        )

      if (event.elaborate) {
        val tags: Map[String, String] = Map(
          "processingStatus" -> "PENDING",
          "processingAttempt" -> "0",
          "processingUpdatedAt" ->
            java.time.Instant.now()
              .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
              .toString
        )

        options.setTags(tags.asJava)
      }

      blobClient.uploadWithResponse(options)
        .toFuture
        .asScala
        .map[Option[BlobBodyRef]] { _ =>

          log.info(s"FDR1 blob uploaded successfully: $filename")

          Some(
            BlobBodyRef(
              Some(blobClient.getAccountName),
              Some(blobClient.getContainerName),
              Some(filename),
              compressedBytes.length
            )
          )
        }
        .recover {
          case NonFatal(error) =>
            log.error(error, s"Error uploading FDR1 blob: $filename")
            None
        }

    } catch {
      case NonFatal(error) =>
        log.error(error, s"Error preparing FDR1 blob: $filename")
        Future.successful(None)
    }
  }

  override def receive: Receive = {
    case event: FdREventToHistory =>
      val fdrMetadataEnabled = system.settings.config.getBoolean("fdrMetadataEnabled")
      log.debug(s"fdrMetadataEnabled ${fdrMetadataEnabled}")
      if (fdrMetadataEnabled) {
        log.debug(s"FdREventToHistory ${event.retry}")
        saveForHistory(event)
        context.become(idle) // clear reference after processing
      }
    case _ =>
      log.error(s"""########################
                   |FDR METADATA ACT unmanaged message type
                   |########################""".stripMargin)
  }

  def idle: Receive = {
    case event: FdREventToHistory =>
      saveForHistory(event)
  }

}
