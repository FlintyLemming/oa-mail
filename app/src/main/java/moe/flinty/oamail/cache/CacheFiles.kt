package moe.flinty.oamail.cache

import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException

interface PhysicalDiskMeter {
    /**
     * Returns physical disk allocation in bytes for [path].
     * Must fail closed with [AppFailureException] ([AppFailure.Storage]) on stat or filesystem errors.
     */
    fun allocatedBytes(path: File): Long

    /**
     * Returns filesystem allocation block granularity in bytes for the mount hosting [path].
     * Must fail closed with [AppFailureException] ([AppFailure.Storage]) on error.
     */
    fun allocationBlockSize(path: File): Long

    /**
     * Lists direct children of [directory].
     * Must fail closed with [AppFailureException] ([AppFailure.Storage]) if listing fails.
     */
    fun listChildren(directory: File): List<File>

    fun isDirectory(path: File): Boolean

    fun isSymlink(path: File): Boolean

    /**
     * Returns true if [path] exists, false strictly on ENOENT, and throws
     * [AppFailureException] ([AppFailure.Storage]) on any other filesystem error.
     */
    fun exists(path: File): Boolean
}

object AndroidPhysicalDiskMeter : PhysicalDiskMeter {
    private const val POSIX_STAT_BLOCK_BYTES = 512L

    override fun allocatedBytes(path: File): Long {
        val stat = lstatOrThrow(path)
        if (OsConstants.S_ISLNK(stat.st_mode)) {
            throw AppFailureException(AppFailure.Storage)
        }
        if (stat.st_blocks < 0L || stat.st_size < 0L) {
            throw AppFailureException(AppFailure.Storage)
        }
        val blocksBytes = try {
            Math.multiplyExact(stat.st_blocks, POSIX_STAT_BLOCK_BYTES)
        } catch (_: ArithmeticException) {
            throw AppFailureException(AppFailure.Storage)
        }
        if (OsConstants.S_ISDIR(stat.st_mode)) {
            return blocksBytes
        }
        if (OsConstants.S_ISREG(stat.st_mode)) {
            if (stat.st_size == 0L) {
                return blocksBytes
            }
            val blockSize = allocationBlockSize(path.parentFile ?: path)
            val minLogicalAllocation = try {
                roundUpToBlock(stat.st_size, blockSize)
            } catch (_: ArithmeticException) {
                throw AppFailureException(AppFailure.Storage)
            }
            return maxOf(blocksBytes, minLogicalAllocation)
        }
        throw AppFailureException(AppFailure.Storage)
    }

    override fun allocationBlockSize(path: File): Long {
        var probe: File? = path
        while (probe != null && !exists(probe)) {
            probe = probe.parentFile
        }
        val existing = probe ?: throw AppFailureException(AppFailure.Storage)
        return try {
            val blockSize = StatFs(existing.absolutePath).blockSizeLong
            if (blockSize <= 0L) {
                throw AppFailureException(AppFailure.Storage)
            }
            blockSize
        } catch (failure: AppFailureException) {
            throw failure
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.Storage)
        }
    }

    override fun listChildren(directory: File): List<File> {
        val children = try {
            directory.listFiles()
        } catch (_: Exception) {
            throw AppFailureException(AppFailure.Storage)
        }
        return children?.toList() ?: throw AppFailureException(AppFailure.Storage)
    }

    override fun isDirectory(path: File): Boolean =
        OsConstants.S_ISDIR(lstatOrThrow(path).st_mode)

    override fun isSymlink(path: File): Boolean =
        OsConstants.S_ISLNK(lstatOrThrow(path).st_mode)

    override fun exists(path: File): Boolean = try {
        Os.lstat(path.absolutePath)
        true
    } catch (error: ErrnoException) {
        if (error.errno == OsConstants.ENOENT) {
            false
        } else {
            throw AppFailureException(AppFailure.Storage)
        }
    } catch (_: Exception) {
        throw AppFailureException(AppFailure.Storage)
    }

    private fun lstatOrThrow(path: File) = try {
        Os.lstat(path.absolutePath)
    } catch (_: Exception) {
        throw AppFailureException(AppFailure.Storage)
    }
}

data class CacheDiskScan(
    val databaseBytes: Long,
    val contentBytes: Long,
    val temporaryBytes: Long,
    val blockSizeBytes: Long,
) {
    val totalBytes: Long
        get() = Math.addExact(Math.addExact(databaseBytes, contentBytes), temporaryBytes)
}

class CacheFiles(
    val rootDir: File,
    private val meter: PhysicalDiskMeter = AndroidPhysicalDiskMeter,
) {
    val databaseFile: File = File(rootDir, DATABASE_FILENAME)
    val walFile: File = File(rootDir, "$DATABASE_FILENAME-wal")
    val shmFile: File = File(rootDir, "$DATABASE_FILENAME-shm")
    val journalFile: File = File(rootDir, "$DATABASE_FILENAME-journal")
    val objectsDir: File = File(rootDir, OBJECTS_DIR_NAME)
    val stagingDir: File = File(rootDir, STAGING_DIR_NAME)
    val tempDir: File = File(rootDir, TEMP_DIR_NAME)
    val shareDir: File = File(rootDir, SHARE_DIR_NAME)

    fun allocationBlockSize(): Long = meter.allocationBlockSize(rootDir)

    fun roundUpReservation(bytes: Long): Long {
        require(bytes >= 0L) { "Reservation bytes must be non-negative" }
        val blockSize = allocationBlockSize()
        return try {
            roundUpToBlock(bytes, blockSize)
        } catch (_: ArithmeticException) {
            throw AppFailureException(AppFailure.Limit)
        }
    }

    fun measureFileOrZeroIfMissing(file: File): Long {
        if (!meter.exists(file)) return 0L
        if (meter.isSymlink(file) || meter.isDirectory(file)) {
            throw AppFailureException(AppFailure.Storage)
        }
        return meter.allocatedBytes(file)
    }

    fun exists(file: File): Boolean = meter.exists(file)

    fun isSymlink(file: File): Boolean = meter.isSymlink(file)

    fun countMissingDirectoriesFor(targetFile: File): Int {
        require(isInsideRoot(targetFile)) { "Target file must stay inside managed cache root" }
        var missing = 0
        var dir: File? = targetFile.parentFile
        val normalizedRoot = normalizedPath(rootDir)
        while (dir != null) {
            val normalizedDir = normalizedPath(dir)
            if (!meter.exists(dir)) {
                missing++
            }
            if (normalizedDir == normalizedRoot) {
                break
            }
            dir = dir.parentFile
        }
        return missing
    }

    fun scan(): CacheDiskScan {
        val blockSize = allocationBlockSize()
        if (!meter.exists(rootDir)) {
            return CacheDiskScan(
                databaseBytes = 0L,
                contentBytes = 0L,
                temporaryBytes = 0L,
                blockSizeBytes = blockSize,
            )
        }
        if (meter.isSymlink(rootDir) || !meter.isDirectory(rootDir)) {
            throw AppFailureException(AppFailure.Storage)
        }

        var databaseBytes = meter.allocatedBytes(rootDir)
        var contentBytes = 0L
        var temporaryBytes = 0L

        for (child in meter.listChildren(rootDir)) {
            if (meter.isSymlink(child)) {
                throw AppFailureException(AppFailure.Storage)
            }
            val childIsDir = meter.isDirectory(child)
            when {
                !childIsDir && isDatabaseFileName(child.name) -> {
                    databaseBytes = checkedAddStorage(databaseBytes, meter.allocatedBytes(child))
                }
                childIsDir && child.name == OBJECTS_DIR_NAME -> {
                    contentBytes = checkedAddStorage(contentBytes, measureSubtree(child))
                }
                else -> {
                    temporaryBytes = checkedAddStorage(temporaryBytes, measureSubtree(child))
                }
            }
        }

        return CacheDiskScan(
            databaseBytes = databaseBytes,
            contentBytes = contentBytes,
            temporaryBytes = temporaryBytes,
            blockSizeBytes = blockSize,
        )
    }

    fun resolveSafeRelative(relativePath: String): File {
        require(relativePath.isNotBlank()) { "Relative path must not be blank" }
        require(!relativePath.startsWith("/") && !relativePath.startsWith("\\")) {
            "Relative path must not be absolute"
        }
        require(!relativePath.contains('\u0000')) { "Relative path contains invalid character" }
        val segments = relativePath.split('/', '\\')
        require(segments.none { it.isEmpty() || it == "." || it == ".." }) {
            "Relative path contains unsafe traversal segment"
        }
        val candidate = File(rootDir, relativePath)
        require(isInsideRoot(candidate)) { "Resolved path escapes managed cache root" }
        return candidate
    }

    fun isInsideRoot(file: File): Boolean {
        val rootPath = normalizedPath(rootDir)
        val candidatePath = normalizedPath(file)
        return candidatePath.startsWith(rootPath + File.separator)
    }

    private fun measureSubtree(root: File): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val entry = stack.removeLast()
            if (meter.isSymlink(entry)) {
                throw AppFailureException(AppFailure.Storage)
            }
            total = checkedAddStorage(total, meter.allocatedBytes(entry))
            if (meter.isDirectory(entry)) {
                for (child in meter.listChildren(entry)) {
                    stack.addLast(child)
                }
            }
        }
        return total
    }

    private fun isDatabaseFileName(name: String): Boolean =
        name == DATABASE_FILENAME || name.startsWith("$DATABASE_FILENAME-")

    private fun normalizedPath(file: File): String = try {
        file.canonicalFile.path
    } catch (_: Exception) {
        file.absoluteFile.normalize().path
    }

    private fun checkedAddStorage(a: Long, b: Long): Long = try {
        Math.addExact(a, b)
    } catch (_: ArithmeticException) {
        throw AppFailureException(AppFailure.Storage)
    }

    override fun toString(): String = "CacheFiles(redacted)"

    companion object {
        const val DATABASE_FILENAME = "mail_cache.db"
        const val OBJECTS_DIR_NAME = "objects"
        const val STAGING_DIR_NAME = "staging"
        const val TEMP_DIR_NAME = "temp"
        const val SHARE_DIR_NAME = "share"
    }
}
