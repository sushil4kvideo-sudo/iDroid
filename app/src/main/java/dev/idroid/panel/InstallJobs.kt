// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class InstallJobs(home: File) {
    @JvmField
    val inbox = File(home, "root/private/var/mobile/Media/iDroidInbox")
    private val transactions = File(home, "root/private/var/mobile/Library/iDroidInstallTransactions")
    private val jobs = File(home, "root/private/var/idroid/install-jobs")
    private val results = File(inbox, ".results")

    class Job(
        @JvmField val id: String,
        @JvmField val name: String
    ) {
        @JvmField var stage: String = "queued"
        @JvmField var detail: String = ""
        @JvmField var bytes: Long = 0L

        fun finished(): Boolean = when (stage) {
            "installed", "restored", "failed", "invalid", "unpack_failed", "interrupted", "unknown" -> true
            else -> false
        }
    }

    @Throws(IOException::class)
    fun save(job: Job, stage: String, detail: String) {
        Files.createDirectories(jobs.toPath())
        job.stage = stage
        job.detail = clean(detail)
        val tmp = File(jobs, "${job.id}.tmp")
        val value = "${clean(job.name)}\n${job.bytes}\n$stage\n${job.detail}"
        Files.deleteIfExists(tmp.toPath())
        Files.write(tmp.toPath(), value.toByteArray(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW)
        Files.move(tmp.toPath(), File(jobs, job.id).toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    @Throws(IOException::class)
    fun fail(job: Job, staging: File?, reason: String) {
        if (staging != null) deletePart(staging)
        save(job, "unpack_failed", reason)
    }

    private fun published(id: String): Boolean =
        File(inbox, id).isDirectory || File(transactions, id).isDirectory

    fun list(): List<Job> {
        val all = ArrayList<Job>()
        val ids = jobs.list() ?: return all
        ids.sortDescending()
        for (id in ids) {
            if (!id.matches(ID_REGEX)) continue
            try {
                val row = read(File(jobs, id)).split("\n", limit = 4)
                if (row.size != 4) continue
                val j = Job(id, row[0])
                j.bytes = row[1].toLong()
                j.stage = row[2]
                j.detail = row[3]
                if ("waiting" == j.stage) {
                    val pending = File(inbox, "$id.part").isDirectory || published(id)
                    val receipt = read(File(results, id)).split("\n", limit = 2)
                    if (receipt.size == 2) {
                        j.stage = receipt[0]
                        j.detail = clean(receipt[1])
                    }
                    if (!pending && !j.finished()) j.stage = "unknown"
                }
                all.add(j)
            } catch (_: IOException) {
            } catch (_: NumberFormatException) {
            }
        }
        return all
    }

    @Throws(IOException::class)
    fun recover() {
        var keep = 0
        for (j in list()) {
            val part = File(inbox, "${j.id}.part")
            if ("queued" == j.stage || "unpacking" == j.stage || ("waiting" == j.stage && part.isDirectory)) {
                if (published(j.id)) save(j, "waiting", "")
                else {
                    deletePart(part)
                    save(j, "interrupted", "")
                }
            }
            if (j.finished() && ++keep > 32 && !published(j.id)) {
                Files.deleteIfExists(File(jobs, j.id).toPath())
                Files.deleteIfExists(File(results, j.id).toPath())
            }
        }
        inbox.listFiles()?.forEach { f ->
            if (f.name.matches(PART_REGEX) && System.currentTimeMillis() - f.lastModified() > 86400000L) {
                deletePart(f)
            }
        }
    }

    companion object {
        private const val STAMP = "[0-9]{8}-[0-9]{6}-[0-9]{3}"
        private val ID_REGEX = Regex("$STAMP-[0-9a-f-]{36}")
        private val PART_REGEX = Regex("$STAMP(-[0-9a-f-]{36})?\\.part")
        private var lastId = 0L

        @JvmStatic
        @Synchronized
        fun newId(): String {
            lastId = maxOf(System.currentTimeMillis(), lastId + 1)
            return "${SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date(lastId))}-${UUID.randomUUID()}"
        }

        private fun clean(s: String?): String {
            if (s == null) return ""
            return s.take(300).replace(Regex("\\p{Cntrl}"), " ")
        }

        @JvmStatic
        @Throws(IOException::class)
        fun payloadFile(staging: File, name: String): File? {
            if (!name.startsWith("Payload/") || name == "Payload/") return null
            val root = File(staging.canonicalFile, "Payload")
            val file = File(staging, name).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) {
                throw IOException("Invalid IPA payload path")
            }
            return file
        }

        @Throws(IOException::class)
        private fun read(f: File): String {
            if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) return ""
            val buf = ByteArray(4096)
            var n = 0
            Files.newInputStream(f.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                while (n < buf.size) {
                    val i = input.read(buf, n, buf.size - n)
                    if (i <= 0) break
                    n += i
                }
            }
            return String(buf, 0, n, StandardCharsets.UTF_8)
        }

        @JvmStatic
        fun deletePart(f: File) {
            if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                f.listFiles()?.forEach { deletePart(it) }
            }
            f.delete()
        }
    }
}
