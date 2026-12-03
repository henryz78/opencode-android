package ai.opencode.feature.system.localserver

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.GZIPOutputStream
import java.util.zip.GZIPInputStream

class LocalServerTests {
    @get:Rule val isolation = TestIsolationRule()
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun extractsFilesDirectoriesLinksAndLongNames() {
        val longName = "usr/share/" + "a".repeat(120) + "/file.txt"
        val tar = TarBuilder()
            .directory("usr/", mode = "755")
            .directory("usr/bin/", mode = "555")
            .file("usr/bin/tool", "#!/bin/sh\n", mode = "755")
            .symlink("usr/bin/sh", "dash")
            .symlink("bin", "usr/bin")
            .hardLink("usr/bin/tool2", "usr/bin/tool")
            .paxFile(longName, "long")
            .file("../escape", "nope")
            .build()
        val root = folder.newFolder("root")

        val summary = TarExtractor(root).extract(ByteArrayInputStream(tar))

        assertEquals("#!/bin/sh\n", File(root, "usr/bin/tool").readText())
        assertTrue(File(root, "usr/bin/tool").canExecute())
        assertEquals("dash", Files.readSymbolicLink(File(root, "usr/bin/sh").toPath()).toString())
        assertEquals("usr/bin", Files.readSymbolicLink(File(root, "bin").toPath()).toString())
        assertEquals("#!/bin/sh\n", File(root, "usr/bin/tool2").readText())
        assertFalse(Files.isSymbolicLink(File(root, "usr/bin/tool2").toPath()))
        assertEquals("long", File(root, longName).readText())
        assertFalse(File(root.parentFile, "escape").exists())
        // A read-only directory in the archive stays writable by its owner, so it can be removed.
        assertTrue(File(root, "usr/bin").canWrite())
        assertEquals(2, summary.files)
        assertEquals(2, summary.symlinks)
        assertEquals(1, summary.hardLinks)
    }

    @Test
    fun stripsComponentsAndFilters() {
        val tar = TarBuilder()
            .file("package/package.json", "{}")
            .file("package/bin/opencode", "ELF", mode = "755")
            .build()
        val bin = folder.newFolder("bin")

        TarExtractor(bin, stripComponents = 2, include = { it == "opencode" }).extract(ByteArrayInputStream(tar))

        assertEquals(listOf("opencode"), bin.list()!!.toList())
        assertEquals("ELF", File(bin, "opencode").readText())
    }

    @Test
    fun deleteTreeDoesNotFollowSymlinksOutOfTheTree() {
        val outside = folder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        val tree = folder.newFolder("tree")
        File(tree, "a/b").mkdirs()
        File(tree, "a/b/file").writeText("x")
        Files.createSymbolicLink(File(tree, "a/link").toPath(), outside.toPath())

        LocalServerRuntime.deleteTree(tree.toPath())

        assertFalse(tree.exists())
        assertEquals("keep", File(outside, "keep.txt").readText())
    }

    @Test
    fun prootRunsTheGuestAsFakeRootInsideDebian() {
        val paths = LocalServerPaths(File("/data/app-files/local-server"), File("/data/app/lib/arm64"))

        val arguments = ProotCommand.arguments(paths, ProotCommand.serve(4096), unreadableProc = listOf("stat"))
        val environment = ProotCommand.environment(paths, mapOf("OPENCODE_PASSWORD" to "secret"))

        assertEquals("/data/app/lib/arm64/libproot.so", arguments.first())
        assertTrue(arguments.containsAll(listOf("--kill-on-exit", "--link2symlink", "-0")))
        assertEquals("/data/app-files/local-server/debian", arguments[arguments.indexOf("-r") + 1])
        assertTrue("/data/app-files/local-server/proc/stat:/proc/stat" in arguments)
        assertFalse("/data/app-files/local-server/proc/loadavg:/proc/loadavg" in arguments)
        assertEquals(
            listOf("/usr/local/bin/opencode", "serve", "--hostname", "127.0.0.1", "--port", "4096"),
            arguments.takeLast(6),
        )
        assertEquals("/data/app/lib/arm64/libproot_loader.so", environment["PROOT_LOADER"])
        assertEquals("/data/app-files/local-server/proot-tmp", environment["PROOT_TMP_DIR"])
        assertEquals("secret", environment["OPENCODE_PASSWORD"])
    }

    @Test
    fun sharedStorageIsBoundOnlyWhenAllowed() {
        val paths = LocalServerPaths(File("/data/app-files/local-server"), File("/data/app/lib/arm64"))

        val without = ProotCommand.arguments(paths, listOf("/bin/true"))
        val with = ProotCommand.arguments(paths, listOf("/bin/true"), sharedStorage = "/storage/emulated/0")

        assertFalse(without.any { it.startsWith("/storage") })
        assertTrue("/storage/emulated/0:/sdcard" in with)
        assertTrue("/storage" in with)
    }

    @Test
    fun chinaMirrorsComeFirstAndKeepTheSameDigest() {
        val default = LocalServerArtifacts.debianRootfs(chinaMirrors = false)
        val china = LocalServerArtifacts.debianRootfs(chinaMirrors = true)

        assertTrue(default.urls.first().startsWith("https://raw.githubusercontent.com/"))
        assertTrue(china.urls.first().startsWith("https://docker.1ms.run/v2/library/debian/blobs/sha256:"))
        assertTrue(china.urls.containsAll(default.urls))
        assertEquals(default.digest, china.digest)
        assertTrue(LocalServerArtifacts.opencode("2.4.3", "x", 0, chinaMirrors = true).urls.first().startsWith("https://registry.npmmirror.com/"))
        assertTrue(LocalServerArtifacts.opencodeLatestURLs(chinaMirrors = false).first().startsWith("https://registry.npmjs.org/"))
    }

    @Test
    fun versionsCompareNumericallyAndIntegrityDecodesToHex() {
        assertTrue(LocalServerArtifacts.compareVersions("2.10.0", "2.9.9") > 0)
        assertTrue(LocalServerArtifacts.compareVersions("2.4.3", "2.4.3") == 0)
        assertTrue(LocalServerArtifacts.compareVersions("2.4", "2.4.1") < 0)
        assertEquals(
            LocalServerArtifacts.opencode.digest,
            LocalServerArtifacts.sha512Hex(
                "sha512-oDzDRdet9y+pKrhpKpbLxBgijo21QmnrXyj5FpkZYCrnCa/vU1Jq9dVDJDpX1iggM4vn0TRbwUvE4CzlxwgcgA==",
            ),
        )
        assertEquals(null, LocalServerArtifacts.sha512Hex("sha1-abc"))
    }

    @Test
    fun aFailedUpdateKeepsARunningServerRunning() {
        val running = LocalServerStatus.Running(OpenCodeServer(url = "http://127.0.0.1:4096", username = "opencode", password = "secret"))
        fun after(before: LocalServerStatus, alive: Boolean) =
            LocalServerStatus.afterFailedUpdate(before, alive, LocalServerFailure.download, installed = true)
        val failed = LocalServerStatus.Failed(LocalServerFailure.download, installed = true)

        val stillRunning = after(running, alive = true)
        assertEquals(running.copy(updateFailure = LocalServerFailure.download), stillRunning)
        assertTrue(stillRunning.isBusy)
        // Stopped for the update, or not running before it.
        assertEquals(failed, after(running, alive = false))
        assertEquals(failed, after(LocalServerStatus.Stopped, alive = false))
    }

    @Test
    fun aFailedUpdateIsOfferedAgainUntilItsVersionIsInstalled() {
        val feature = LocalServerFeature()
        val release = OpenCodeRelease("2.4.4", "digest", 0)
        val offered = LocalServerFeature.State(installedVersion = "2.4.3", update = release)

        val tapped = feature.reduce(offered, LocalServerFeature.Action.UpdateTapped).state
        val failed = feature.reduce(tapped, LocalServerFeature.Action.VersionLoaded("2.4.3", null)).state
        val updated = feature.reduce(failed, LocalServerFeature.Action.VersionLoaded("2.4.4", null)).state

        assertEquals(release, failed.update)
        assertEquals(null, updated.update)
    }

    @Test
    fun aBackupHoldsSettingsAndSessionsOrEverythingButTheCache() {
        val home = folder.newFolder("home")
        fun write(path: String) = File(home, path).apply { parentFile!!.mkdirs(); writeText("x") }
        assertFalse(LocalServerBackup.hasData(home.also { File(it, "projects").mkdirs() }))
        write(".config/opencode/opencode.json")
        write(".local/share/opencode/opencode.db")
        write(".local/share/opencode/snapshot/p/HEAD")
        write(".local/share/opencode/log/today.log")
        write(".ssh/id_ed25519")
        write(".cache/opencode/models.json")
        write(".bashrc")
        write("projects/app/main.kt")

        assertEquals(
            listOf(".config/opencode", ".ssh", ".local/share/opencode/opencode.db"),
            LocalServerBackup.paths(home, includesProjects = false),
        )
        assertEquals(listOf(".bashrc", ".config", ".local", ".ssh", "projects"), LocalServerBackup.paths(home, includesProjects = true))
        assertTrue(LocalServerBackup.hasData(home))
    }

    @Test
    fun anImportReplacesOnlyWhatItsBackupHolds() {
        val home = folder.newFolder("home")
        File(home, ".config/opencode").mkdirs()
        File(home, "projects/app").mkdirs()
        File(home, ".cache").mkdirs()
        val config = LocalServerBackupManifest(false, Instant.EPOCH, "2.4.3", listOf(".config/opencode", ".ssh"))
        val full = config.copy(includesProjects = true, paths = listOf("projects"))

        // Nothing at .ssh to set aside yet; projects stay.
        assertEquals(listOf(".config/opencode"), LocalServerBackup.replaced(home, config))
        assertEquals(listOf(".config", "projects"), LocalServerBackup.replaced(home, full))
    }

    @Test
    fun backupPathsNeverLeaveTheHomeFolder() {
        val home = folder.newFolder("home")
        val outside = folder.newFolder("outside")
        File(home, "projects").mkdirs()
        listOf("", "/etc", "../x", "a/../../x", "a//b", "./a").forEach { assertFalse(it, LocalServerBackup.isSafe(it)) }
        assertTrue(LocalServerBackup.isInside(home, "projects/app"))
        assertTrue(LocalServerBackup.isInside(home, ".ssh"))
        val linked = try {
            Files.createSymbolicLink(File(home, "sdcard").toPath(), outside.toPath())
            true
        } catch (_: Exception) {
            false
        }
        if (linked) assertFalse(LocalServerBackup.isInside(home, "sdcard/Download"))
    }

    @Test
    fun filesAppDocumentsStayInsideTheHomeFolder() {
        val home = folder.newFolder("home")
        File(home, "projects").mkdirs()
        assertEquals(home, LocalServerDocuments.file(home, "root"))
        assertEquals(File(home, "projects/app"), LocalServerDocuments.file(home, "root/projects/app"))
        listOf("", "projects", "root/", "root/../x", "root//a", "/root/a", "rootx/a").forEach {
            assertEquals(it, null, LocalServerDocuments.file(home, it))
        }
        assertTrue(LocalServerDocuments.isChild("root/projects", "root/projects/app/main.kt"))
        assertFalse(LocalServerDocuments.isChild("root/projects", "root/projects-old"))
    }

    @Test
    fun newFilesAppDocumentsGetAFreeName() {
        assertEquals("a_b", LocalServerDocuments.cleanName("a/b"))
        assertEquals("_", LocalServerDocuments.cleanName(".."))
        val taken = setOf("notes.md", "notes (2).md", ".env")
        assertEquals("notes (3).md", LocalServerDocuments.freeName("notes.md", taken::contains))
        assertEquals(".env (2)", LocalServerDocuments.freeName(".env", taken::contains))
        assertEquals("todo.md", LocalServerDocuments.freeName("todo.md", taken::contains))
    }

    @Test
    fun theManifestComesFirstAndIsReadBack() {
        val manifest = LocalServerBackupManifest(
            includesProjects = true,
            created = Instant.parse("2026-12-02T07:30:00Z"),
            opencodeVersion = "2.4.3",
            paths = listOf(".config", "projects"),
        )
        fun gzip(tar: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(tar) } }.toByteArray()
        val backup = gzip(TarBuilder().file(LocalServerBackup.MANIFEST_NAME, manifest.toJson()).file("root/.config/x", "x").build())
        val other = gzip(TarBuilder().file("root/.config/x", "x").file(LocalServerBackup.MANIFEST_NAME, manifest.toJson()).build())
        val climbing = gzip(TarBuilder().file(LocalServerBackup.MANIFEST_NAME, manifest.copy(paths = listOf("../etc")).toJson()).build())

        assertEquals(manifest, LocalServerBackup.readManifest(ByteArrayInputStream(backup)))
        assertEquals(null, LocalServerBackup.readManifest(ByteArrayInputStream(other)))
        assertEquals(null, LocalServerBackup.readManifest(ByteArrayInputStream(climbing)))
        assertEquals(null, LocalServerBackup.readManifest(ByteArrayInputStream("not gzip".toByteArray())))
    }

    @Test
    fun backupsAreDebiansTarOverTheHomeFolder() {
        assertEquals(
            listOf("/bin/tar", "-czf", "-", "-C", "/", "opencode-backup.json", "root/.config/opencode", "root/.ssh"),
            LocalServerBackup.exportCommand(listOf(".config/opencode", ".ssh")),
        )
        assertEquals(listOf("/bin/tar", "-xzf", "-", "-C", "/", "root/.ssh"), LocalServerBackup.importCommand(listOf(".ssh")))
        val now = Instant.parse("2026-12-02T07:30:00Z")
        assertEquals("opencode-phone-config-2026-12-02.tar.gz", LocalServerBackup.fileName(false, now, ZoneOffset.UTC))
        assertEquals("opencode-phone-full-2026-12-02.tar.gz", LocalServerBackup.fileName(true, now, ZoneOffset.UTC))
        assertEquals("opencode-phone-before-import-2026-12-02-0730.tar.gz", LocalServerBackup.savedFileName(now, ZoneOffset.UTC))
    }

    @Test
    fun importingAsksAgainOnlyWhenThereIsDataToReplace() {
        val feature = LocalServerFeature()
        val manifest = LocalServerBackupManifest(false, Instant.EPOCH, "2.4.3", listOf(".config/opencode"))
        val installed = LocalServerFeature.State(status = LocalServerStatus.Stopped)
        fun loaded(savesCurrent: Boolean) =
            feature.reduce(installed, LocalServerFeature.Action.ImportReviewLoaded("content://backup", manifest, installsFirst = false, savesCurrent = savesCurrent)).state

        val first = loaded(savesCurrent = true)
        assertEquals(false, first.importReview?.isFinalStep)
        val second = feature.reduce(first, LocalServerFeature.Action.ImportContinued).state
        assertEquals(true, second.importReview?.isFinalStep)
        assertEquals(null, feature.reduce(second, LocalServerFeature.Action.ImportContinued).state.importReview)

        // Nothing to replace (or install and restore): one confirmation.
        assertEquals(null, feature.reduce(loaded(savesCurrent = false), LocalServerFeature.Action.ImportContinued).state.importReview)
        assertEquals(null, feature.reduce(second, LocalServerFeature.Action.ImportCancelled).state.importReview)

        val notABackup = feature.reduce(installed, LocalServerFeature.Action.ImportReviewLoaded("content://x", null, false, false)).state
        assertEquals(LocalServerBackupOutcome.Failed(LocalServerBackupFailure.notABackup, importing = true), notABackup.backupOutcome)
        assertEquals(null, feature.reduce(notABackup, LocalServerFeature.Action.BackupOutcomeDismissed).state.backupOutcome)
    }

    @Test
    fun exportAsksWhetherProjectsGoToo() {
        val feature = LocalServerFeature()
        val options = feature.reduce(LocalServerFeature.State(status = LocalServerStatus.Stopped), LocalServerFeature.Action.ExportTapped).state
        assertEquals(false, options.exportOptions)
        val withProjects = feature.reduce(options, LocalServerFeature.Action.ExportProjectsToggled(true)).state
        assertEquals(true, withProjects.exportOptions)
        assertEquals(null, feature.reduce(withProjects, LocalServerFeature.Action.ExportCancelled).state.exportOptions)
        // A stop the person made isn't reported back to them.
        assertEquals(
            null,
            feature.reduce(options, LocalServerFeature.Action.BackupFinished(LocalServerBackupOutcome.Failed(LocalServerBackupFailure.cancelled, importing = true))).state.backupOutcome,
        )
    }

    /** Opt-in: unpacks the real Debian rootfs given in LOCAL_SERVER_ROOTFS (see LocalServerArtifacts). */
    @Test
    fun unpacksTheDebianRootfs() {
        val archive = System.getenv("LOCAL_SERVER_ROOTFS")?.let(::File)
        assumeTrue(archive != null && archive.isFile)
        val root = folder.newFolder("debian")

        val summary = GZIPInputStream(archive!!.inputStream().buffered()).use { TarExtractor(root).extract(it) }

        assertTrue(summary.files > 2000)
        assertEquals("dash", Files.readSymbolicLink(File(root, "usr/bin/sh").toPath()).toString())
        assertEquals("usr/bin", Files.readSymbolicLink(File(root, "bin").toPath()).toString())
        assertTrue(File(root, "usr/bin/apt-get").canExecute())
        assertTrue(File(root, "etc/os-release").readText().contains("trixie"))
        assertEquals(LocalServerArtifacts.debianRootfs.digest, LocalServerRuntime.digest(archive, "SHA-256"))
    }

    /** Writes ustar entries, with PAX headers for long names. */
    private class TarBuilder {
        private val out = ByteArrayOutputStream()

        fun file(name: String, text: String, mode: String = "644") = entry(name, '0', text.toByteArray(), mode)
        fun directory(name: String, mode: String = "755") = entry(name, '5', ByteArray(0), mode)
        fun symlink(name: String, target: String) = entry(name, '2', ByteArray(0), "777", link = target)
        fun hardLink(name: String, target: String) = entry(name, '1', ByteArray(0), "644", link = target)

        fun paxFile(name: String, text: String): TarBuilder {
            val record = "path=$name\n"
            var length = record.length + 3
            while ("$length $record".length != length) length = "$length $record".length
            entry("PaxHeaders/x", 'x', "$length $record".toByteArray(), "644")
            return entry("placeholder", '0', text.toByteArray(), "644")
        }

        fun build(): ByteArray {
            out.write(ByteArray(1024))
            return out.toByteArray()
        }

        private fun entry(name: String, type: Char, data: ByteArray, mode: String, link: String = ""): TarBuilder {
            val header = ByteArray(512)
            fun put(offset: Int, text: String) = text.toByteArray().copyInto(header, offset)
            put(0, name.take(100))
            put(100, mode.padStart(7, '0'))
            put(108, "0000000")
            put(116, "0000000")
            put(124, data.size.toString(8).padStart(11, '0'))
            put(136, "00000000000")
            put(148, "        ")
            header[156] = type.code.toByte()
            put(157, link)
            put(257, "ustar\u000000")
            val checksum = header.sumOf { it.toInt() and 0xff }
            put(148, checksum.toString(8).padStart(6, '0') + "\u0000 ")
            out.write(header)
            out.write(data)
            out.write(ByteArray((512 - data.size % 512) % 512))
            return this
        }
    }

    @Test
    fun configFilesStayInsideTheConfigFolder() {
        val files = LocalServerConfigFiles(File(folder.root, ".config/opencode"))
        files.write("skills/review/SKILL.md", "body")
        files.write("opencode.json", "{}")
        files.write("skills/.hidden/SKILL.md", "x")
        assertEquals(listOf("skills/review/SKILL.md"), files.list("skills"))
        assertEquals("body", files.read("skills/review/SKILL.md"))
        files.delete("skills/review")
        assertEquals(emptyList<String>(), files.list("skills").filter { !it.contains(".hidden") })
        assertEquals("{}", files.read("opencode.json"))
        for (path in listOf("../secret", "/etc/passwd", "skills/../../x")) {
            assertTrue(runCatching { files.write(path, "x") }.isFailure)
        }
    }
}
