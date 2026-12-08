package party.qwer.iris

import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import java.io.File

// SendMsg : ye-seola/go-kdb

class Replier {
    companion object {
        private fun sendMessageInternal(
            referer: String,
            chatId: Long,
            msg: String,
            threadId: Long?
        ) {
            val intent = Intent().apply {
                component = ComponentName(
                    "com.kakao.talk", "com.kakao.talk.notification.NotificationActionService"
                )
                putExtra("noti_referer", referer)
                putExtra("chat_id", chatId)

                putExtra("is_chat_thread_notification", threadId != null)
                if (threadId != null) {
                    putExtra("thread_id", threadId)
                }

                action = "com.kakao.talk.notification.REPLY_MESSAGE"

                val results = Bundle().apply {
                    putCharSequence("reply_message", msg)
                }

                val remoteInput = RemoteInput.Builder("reply_message").build()
                RemoteInput.addResultsToIntent(arrayOf(remoteInput), this, results)
            }

            AndroidHiddenApi.startService(intent)
        }

        /** Send one text intent. Ordering and retries are owned by ReplyDispatcher. */
        fun sendMessageNow(referer: String, chatId: Long, msg: String, threadId: Long?) {
            sendMessageInternal(referer, chatId, msg, threadId)
        }

        /** Send one or more image intents. */
        fun sendImagesNow(room: Long, base64ImageDataStrings: List<String>) {
            sendMultiplePhotosInternal(room, base64ImageDataStrings)
        }

        fun sendFileNow(room: Long, fileName: String, mimeType: String, base64Data: String) {
            val safeName = fileName
                .replace(Regex("[\\\\/\\u0000-\\u001f]"), "_")
                .replace("..", "_")
                .trim()
                .take(120)
                .ifBlank { "attachment.bin" }
            val sendDir = File(IMAGE_DIR_PATH, "file_${System.currentTimeMillis()}").apply {
                if (!exists()) {
                    mkdirs()
                }
            }
            val decodedBytes = Base64.decode(base64Data, Base64.DEFAULT)
            val targetFile = File(sendDir, safeName).apply {
                writeBytes(decodedBytes)
            }
            val fileUri = Uri.fromFile(targetFile)
            mediaScan(fileUri)

            val intent = Intent(Intent.ACTION_SEND).apply {
                setPackage("com.kakao.talk")
                type = mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, fileUri)
                putExtra("key_id", room)
                putExtra("key_type", 1)
                putExtra("key_from_direct_share", true)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            try {
                AndroidHiddenApi.startActivity(intent)
            } catch (e: Exception) {
                System.err.println("Error starting activity for sending file: $e")
                throw e
            }
        }

        private fun sendMultiplePhotosInternal(room: Long, base64ImageDataStrings: List<String>) {
            val picDir = File(IMAGE_DIR_PATH).apply {
                if (!exists()) {
                    mkdirs()
                }
            }

            val uris = base64ImageDataStrings.mapIndexed { idx, base64ImageDataString ->
                val decodedImage = Base64.decode(base64ImageDataString, Base64.DEFAULT)
                val timestamp = System.currentTimeMillis().toString()

                val imageFile = File(picDir, "${timestamp}_${idx}.png").apply {
                    writeBytes(decodedImage)
                }

                val imageUri = Uri.fromFile(imageFile)
                mediaScan(imageUri)
                imageUri
            }

            if (uris.isEmpty()) {
                System.err.println("No image URIs created, cannot send multiple photos.")
                return
            }

            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                setPackage("com.kakao.talk")
                type = "image/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                putExtra("key_id", room)
                putExtra("key_type", 1)
                putExtra("key_from_direct_share", true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }

            try {
                AndroidHiddenApi.startActivity(intent)
            } catch (e: Exception) {
                System.err.println("Error starting activity for sending multiple photos: $e")
                throw e
            }
        }

        private fun mediaScan(uri: Uri) {
            val mediaScanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                data = uri
            }
            AndroidHiddenApi.broadcastIntent(mediaScanIntent)
        }
    }
}
