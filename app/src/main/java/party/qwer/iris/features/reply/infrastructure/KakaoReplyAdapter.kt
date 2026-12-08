package party.qwer.iris.features.reply.infrastructure

import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.util.Base64
import party.qwer.iris.KakaoDB
import party.qwer.iris.Replier
import party.qwer.iris.features.reply.domain.KakaoReplyCommitProbe
import party.qwer.iris.features.reply.domain.KakaoReplySender
import party.qwer.iris.features.reply.domain.ReplyCommand
import party.qwer.iris.features.reply.domain.ReplyPayload

/** Executes outbound intents through the existing Kakao integration. */
class KakaoReplySenderAdapter(private val notificationReferer: String) : KakaoReplySender {
    override suspend fun send(command: ReplyCommand) {
        when (val payload = command.payload) {
            is ReplyPayload.Text -> Replier.sendMessageNow(
                notificationReferer,
                command.roomId,
                payload.value,
                command.threadId,
            )

            is ReplyPayload.Images -> {
                require(command.threadId == null) {
                    "threaded image replies are not supported"
                }
                Replier.sendImagesNow(
                    command.roomId,
                    payload.base64Values,
                )
            }

            is ReplyPayload.File -> {
                require(command.threadId == null) {
                    "threaded file replies are not supported"
                }
                Replier.sendFileNow(
                    command.roomId,
                    payload.fileName,
                    payload.mimeType,
                    payload.base64Value,
                )
            }
        }
    }
}

/** Confirms only the local Kakao database commit; it is not a delivery receipt. */
class KakaoReplyCommitProbeAdapter(
    private val kakaoDB: KakaoDB,
    private val timeoutMillis: Long = 10_000,
    private val imageTimeoutMillis: Long = 30_000,
    private val pollingMillis: Long = 100,
) : KakaoReplyCommitProbe {
    override fun latestLogId(): Long = kakaoDB.latestChatLogId()

    override suspend fun awaitOwnRow(command: ReplyCommand, afterLogId: Long): Long? {
        val expectedText = (command.payload as? ReplyPayload.Text)?.value
        val filePayload = command.payload as? ReplyPayload.File
        val expectedFileBytes = filePayload?.let { Base64.getDecoder().decode(it.base64Value).size.toLong() }
        val decodedImages = (command.payload as? ReplyPayload.Images)?.base64Values?.map {
            Base64.getDecoder().decode(it)
        }
        val imageChecksums = decodedImages?.map {
            MessageDigest.getInstance("SHA-1").digest(it)
                .joinToString("") { byte -> "%02x".format(byte) }
        }
        val imageSizeTokens = decodedImages?.map { "size:${it.size}" }.orEmpty()
        val effectiveTimeout = if (expectedText != null) timeoutMillis else imageTimeoutMillis
        val deadline = System.currentTimeMillis() + effectiveTimeout
        while (System.currentTimeMillis() < deadline) {
            val committed = when {
                expectedText != null -> kakaoDB.findOwnTextChatLogAfter(command.roomId, afterLogId, expectedText)
                filePayload != null -> kakaoDB.findOwnFileChatLogsAfter(command.roomId, afterLogId)
                    .firstOrNull { (_, name, size) ->
                        (expectedFileBytes != null && size == expectedFileBytes) ||
                            (name.isNotBlank() && name.equals(filePayload.fileName, ignoreCase = true))
                    }?.first
                else -> matchingImageCommit(
                    imageChecksums.orEmpty(),
                    kakaoDB.findOwnImageChatLogsAfter(command.roomId, afterLogId),
                    expectedSizeTokens = imageSizeTokens,
                )
            }
            if (committed != null) return committed
            delay(pollingMillis)
        }
        return null
    }
}
