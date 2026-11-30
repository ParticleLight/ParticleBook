package app.particlebook.android.ui.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * task-95：把一次已授权的 SAF tree 暴露为只读 HtmlTreeSource。
 *
 * provider 的 children 不分页；单次查询最多接受 1024 个直接子项。用 LIMIT=1025
 * 让 provider 少返回，但绝不信任它：cursor 最多读 1025 行，读到第 1025 行就抛
 * IOException，不调用 getCount() 触发潜在全表扫描，也不使用 OFFSET。
 *
 * task-97：query/open 都是同步阻塞，协程的 ensureActive 在阻塞期间得不到执行。
 * 传入的 [cancellation] 会被转成 provider 的 [CancellationSignal]，取消时能被动中止
 * query；openInputStream 没有 signal 参数，只能在流建立后补偿检查并关闭。
 */
internal class SafHtmlTreeSource(
    context: Context,
    private val treeUri: Uri,
    private val cancellation: HtmlTreeCancellationSignal = HtmlTreeCancellationSignal.NONE,
) : HtmlTreeSource {

    private val resolver: ContentResolver = context.applicationContext.contentResolver

    override val rootId: String = (
        try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (error: Exception) {
            throw IllegalArgumentException("not a tree uri", error)
        }
    ).also {
        if (it.isBlank()) throw IllegalArgumentException("tree document id is blank")
    }

    override fun children(documentId: String): List<HtmlTreeEntry> {
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        cancellation.throwIfCancelled()
        return queryChildren(documentId)
    }

    override fun open(documentId: String): InputStream {
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        cancellation.throwIfCancelled()
        val uri = try {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        } catch (error: Exception) {
            throw IOException("cannot build document uri", error)
        }
        val stream = try {
            resolver.openInputStream(uri) ?: throw IOException("provider returned null stream")
        } catch (error: OperationCanceledException) {
            throw providerCanceled(error, "cannot open document")
        } catch (error: CancellationException) {
            throw providerCanceled(error, "cannot open document")
        } catch (error: IOException) {
            throw error
        } catch (error: Exception) {
            throw IOException("cannot open document", error)
        }
        // openInputStream 没有 CancellationSignal 参数：流建立后立刻补偿检查，
        // 已取消就关闭这条流；不假装能打断任意 provider 的 open。
        if (cancellation.isCancelled) {
            runCatching { stream.close() }
            throw HtmlTreeImportCancelledException()
        }
        return stream
    }

    private fun queryChildren(documentId: String): List<HtmlTreeEntry> {
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        } catch (error: Exception) {
            throw IOException("cannot build children uri", error)
        }
        val args = Bundle().apply {
            putInt(ContentResolver.QUERY_ARG_LIMIT, QUERY_ROW_LIMIT)
        }
        cancellation.throwIfCancelled()
        // query 支持 CancellationSignal：把信号转成 provider 能理解的取消，阻塞中的
        // query 有机会立即返回；provider 不实现时靠后面的前后检查兜底。
        val providerSignal = CancellationSignal()
        val unregister = cancellation.onCancel { providerSignal.cancel() }
        val cursor = try {
            resolver.query(childrenUri, PROJECTION, args, providerSignal)
        } catch (error: OperationCanceledException) {
            throw providerCanceled(error, "cannot query children")
        } catch (error: CancellationException) {
            throw providerCanceled(error, "cannot query children")
        } catch (error: Exception) {
            throw IOException("cannot query children", error)
        } finally {
            unregister()
        }
        if (cursor == null) throw IOException("provider returned null cursor")

        return try {
            cursor.use {
                val idIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                val flagsIndex = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_FLAGS)
                val result = ArrayList<HtmlTreeEntry>()
                var rows = 0
                while (it.moveToNext()) {
                    // 1024 行的游标遍历同样是阻塞区间，逐行检查取消成本可忽略。
                    cancellation.throwIfCancelled()
                    rows += 1
                    if (rows > MAX_CHILDREN) {
                        throw IOException("HTML 文件夹最多包含 " + MAX_CHILDREN + " 个文件和子文件夹")
                    }
                    val childId = it.getString(idIndex)
                    if (childId.isNullOrBlank()) throw IOException("provider returned blank document id")
                    val name = it.getString(nameIndex)
                    if (name.isNullOrEmpty()) throw IOException("provider returned empty display name")
                    if (!it.isNull(flagsIndex)) {
                        val flags = it.getLong(flagsIndex)
                        if ((flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT.toLong()) != 0L) {
                            throw IOException("provider returned virtual document")
                        }
                    }
                    val mimeType = if (it.isNull(mimeIndex)) null else it.getString(mimeIndex)
                    val isDirectory = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (it.isNull(sizeIndex)) {
                        null
                    } else {
                        val value = it.getLong(sizeIndex)
                        if (value < 0L) throw IOException("provider returned negative size")
                        value
                    }
                    result += HtmlTreeEntry(
                        documentId = childId,
                        name = name,
                        isDirectory = isDirectory,
                        sizeBytes = size,
                    )
                }
                // 游标读完后补一次检查：契约调用方看到的是取消，而不是一份陈旧清单。
                cancellation.throwIfCancelled()
                result
            }
        } catch (error: HtmlTreeImportCancelledException) {
            throw error
        } catch (error: IOException) {
            throw error
        } catch (error: CancellationException) {
            throw providerCanceled(error, "cannot read children cursor")
        } catch (error: Exception) {
            throw IOException("cannot read children cursor", error)
        }
    }

    /** provider 因我们取消而抛 OperationCanceledException：翻译成取消，否则照旧包 IOException。 */
    private fun providerCanceled(error: Throwable, message: String): Throwable =
        if (cancellation.isCancelled) {
            HtmlTreeImportCancelledException()
        } else {
            IOException(message, error)
        }
}

private val PROJECTION = arrayOf(
    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
    DocumentsContract.Document.COLUMN_MIME_TYPE,
    DocumentsContract.Document.COLUMN_SIZE,
    DocumentsContract.Document.COLUMN_FLAGS,
)

private const val MAX_CHILDREN = 1024
private const val QUERY_ROW_LIMIT = MAX_CHILDREN + 1
