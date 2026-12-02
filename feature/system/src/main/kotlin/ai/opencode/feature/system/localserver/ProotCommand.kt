package ai.opencode.feature.system.localserver

import android.content.Context
import java.io.File

/**
 * Where the on-device server keeps its files, all under the app's private storage. [nativeLibraryDir]
 * holds `libproot.so` and `libproot_loader.so`, extracted there by the installer.
 */
class LocalServerPaths(val base: File, val nativeLibraryDir: File) {
    constructor(context: Context) : this(File(context.filesDir, "local-server"), File(context.applicationInfo.nativeLibraryDir))

    val proot: File get() = File(nativeLibraryDir, "libproot.so")
    val loader: File get() = File(nativeLibraryDir, "libproot_loader.so")
    val rootfs: File get() = File(base, "debian")
    val rootfsPartial: File get() = File(base, "debian.partial")
    val downloads: File get() = File(base, "downloads")
    /** PRoot's own scratch space (PROOT_TMP_DIR). */
    val prootTmp: File get() = File(base, "proot-tmp")
    /** Stand-ins for /proc files Android doesn't let apps read. */
    val fakeProc: File get() = File(base, "proc")
    val shm: File get() = File(base, "shm")
    val installLog: File get() = File(base, "install.log")
    val serverLog: File get() = File(base, "server.log")
    val state: File get() = File(base, "installed.properties")
    val opencode: File get() = File(rootfs, "usr/local/bin/opencode")
    /** The guest's home folder, /root: what backups hold. */
    val home: File get() = File(rootfs, "root")
    /** What an import replaces, set aside until it has unpacked. */
    val beforeImport: File get() = File(base, "before-import")
    /** Install and restore's copy of the picked backup. */
    val restoreCopy: File get() = File(base, "restore.tar.gz")
}

/**
 * The PRoot command line that runs [guest] inside the Debian root as a fake root user, with the
 * host's /dev, /proc and /sys bound in, and the environment both sides see.
 */
object ProotCommand {
    const val GUEST_HOME = "/root"
    const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /** /proc files bound to [LocalServerPaths.fakeProc] stand-ins when the real one can't be read. */
    val fakeProcFiles = listOf("loadavg", "stat", "uptime", "version", "vmstat")

    /** Where the phone's shared storage appears inside Debian (and `~/sdcard` links to it). */
    const val GUEST_STORAGE = "/sdcard"

    fun arguments(
        paths: LocalServerPaths,
        guest: List<String>,
        unreadableProc: Collection<String> = emptyList(),
        /** The phone's shared storage (`/storage/emulated/0`) when the app may use all of it. */
        sharedStorage: String? = null,
    ): List<String> = buildList {
        add(paths.proot.path)
        add("--kill-on-exit")
        add("--link2symlink")
        add("--sysvipc")
        add("-L")
        add("-0")
        add("-r"); add(paths.rootfs.path)
        add("-b"); add("/dev")
        add("-b"); add("/proc")
        add("-b"); add("/sys")
        add("-b"); add("/proc/self/fd:/dev/fd")
        add("-b"); add("${paths.shm.path}:/dev/shm")
        if (sharedStorage != null) {
            add("-b"); add("/storage")
            add("-b"); add("$sharedStorage:$GUEST_STORAGE")
        }
        for (name in fakeProcFiles) {
            if (name in unreadableProc) { add("-b"); add("${File(paths.fakeProc, name).path}:/proc/$name") }
        }
        add("-w"); add(GUEST_HOME)
        addAll(guest)
    }

    fun environment(paths: LocalServerPaths, extra: Map<String, String> = emptyMap()): Map<String, String> = buildMap {
        put("PROOT_LOADER", paths.loader.path)
        put("PROOT_TMP_DIR", paths.prootTmp.path)
        put("HOME", GUEST_HOME)
        put("USER", "root")
        put("PATH", GUEST_PATH)
        put("LANG", "C.UTF-8")
        put("TERM", "xterm-256color")
        put("TMPDIR", "/tmp")
        putAll(extra)
    }

    /** `apt-get update` then the packages opencode's tools expect. */
    fun aptInstall(packages: List<String>): List<String> {
        val apt = "apt-get -o APT::Sandbox::User=root -o Acquire::Retries=3"
        val script = "$apt update && DEBIAN_FRONTEND=noninteractive $apt install -y --no-install-recommends ${packages.joinToString(" ")}"
        return listOf("/bin/sh", "-c", script)
    }

    fun serve(port: Int): List<String> =
        listOf("/usr/local/bin/opencode", "serve", "--hostname", "127.0.0.1", "--port", port.toString())

    /** Contents for the [fakeProcFiles] stand-ins. */
    fun fakeProcContents(cpuCount: Int): Map<String, String> = mapOf(
        "loadavg" to "0.12 0.07 0.02 2/165 765\n",
        "stat" to buildString {
            append("cpu  1957 0 2877 93280 262 342 254 87 0 0\n")
            for (cpu in 0 until cpuCount.coerceAtLeast(1)) append("cpu$cpu 31 0 64 997 0 0 0 0 0 0\n")
            append("intr 0\nctxt 0\nbtime 0\nprocesses 0\nprocs_running 1\nprocs_blocked 0\nsoftirq 0 0 0 0 0 0 0 0 0 0 0\n")
        },
        "uptime" to "124.08 932.80\n",
        "version" to "Linux version 6.1.0-opencode (opencode@android) #1 SMP PREEMPT\n",
        "vmstat" to "nr_free_pages 0\npgpgin 0\npgpgout 0\npswpin 0\npswpout 0\n",
    )
}
