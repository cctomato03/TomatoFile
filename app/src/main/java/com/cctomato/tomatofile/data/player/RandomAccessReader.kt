package com.cctomato.tomatofile.data.player

import com.cctomato.tomatofile.data.fs.FileSystemClient
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.repo.FileRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile

/**
 * Byte-addressable view of one media file.
 *
 * ijkplayer pulls media through a loopback HTTP server (see [MediaStreamServer]) and the subtitle
 * demuxers read the same bytes through this interface. Everything therefore goes through ranged
 * reads, so a remote file is never fully downloaded up front and seeking behaves identically for
 * local, WebDAV, SMB and FTP sources.
 */
interface RandomAccessReader : Closeable {
    /** Total byte length, or -1 when the backend did not report one. */
    val size: Long

    /** Reads up to [length] bytes at [offset]; a short read means end of file. */
    fun read(offset: Long, length: Int): ByteArray
}

/** Local files use a plain [RandomAccessFile]; no network involved. */
class LocalRandomAccessReader(private val file: File) : RandomAccessReader {
    private val raf = RandomAccessFile(file, "r")

    override val size: Long = raf.length()

    override fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0L || offset >= size || length <= 0) return ByteArray(0)
        val wanted = minOf(length.toLong(), size - offset).toInt()
        val buffer = ByteArray(wanted)
        var done = 0
        synchronized(raf) {
            raf.seek(offset)
            while (done < wanted) {
                val read = raf.read(buffer, done, wanted - done)
                if (read < 0) break
                done += read
            }
        }
        return if (done == wanted) buffer else buffer.copyOf(done)
    }

    override fun close() = raf.close()
}

/**
 * Remote files are read with ranged requests, one stream per call. Memory stays flat, and every
 * backend already implemented by the app keeps working unchanged.
 */
class RemoteRandomAccessReader(
    private val client: FileSystemClient,
    private val path: String,
    override val size: Long
) : RandomAccessReader {

    override fun read(offset: Long, length: Int): ByteArray {
        if (offset < 0L || length <= 0) return ByteArray(0)
        if (size > 0L && offset >= size) return ByteArray(0)
        val wanted = if (size > 0L) minOf(length.toLong(), size - offset).toInt() else length
        val buffer = ByteArray(wanted)
        var done = 0
        // The stream is opened on the IO dispatcher, but reads themselves block, so callers must
        // already be off the main thread (HTTP worker or IO dispatcher).
        runBlocking(Dispatchers.IO) {
            client.openStream(path, offset).use { input ->
                while (done < wanted) {
                    val read = input.read(buffer, done, wanted - done)
                    if (read < 0) break
                    done += read
                }
            }
        }
        return if (done == wanted) buffer else buffer.copyOf(done)
    }

    override fun close() = Unit
}

/** Opens the appropriate reader for a resolved file entry. */
object RandomAccessReaders {
    suspend fun open(
        repository: FileRepository,
        source: FileSource,
        entry: FileEntry
    ): RandomAccessReader = withContext(Dispatchers.IO) {
        if (source.type == SourceType.LOCAL) {
            LocalRandomAccessReader(requireFile(repository, source, entry))
        } else if (entry.size > 0L) {
            RemoteRandomAccessReader(repository.client(source), entry.path, entry.size)
        } else {
            // The HTTP server needs a real byte length for Content-Length, so an unreported size
            // forces a download into the preview cache first.
            LocalRandomAccessReader(requireFile(repository, source, entry))
        }
    }

    private suspend fun requireFile(
        repository: FileRepository,
        source: FileSource,
        entry: FileEntry
    ): File {
        val file = repository.localFile(source, entry)
        if (file.length() <= 0L) throw IllegalStateException("文件为空或无法读取：${entry.name}")
        return file
    }
}