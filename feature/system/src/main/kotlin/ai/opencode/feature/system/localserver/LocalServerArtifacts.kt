package ai.opencode.feature.system.localserver

/**
 * What the on-device server downloads, pinned by digest: a download that doesn't match is
 * discarded. Several URLs serve the same bytes; they're tried in order.
 */
data class LocalServerArtifact(
    val name: String,
    val urls: List<String>,
    /** `MessageDigest` algorithm: `SHA-256` or `SHA-512`. */
    val algorithm: String,
    /** The expected digest, lowercase hex. */
    val digest: String,
    /** In bytes; 0 when the source doesn't say. */
    val size: Long,
)

/** An opencode release on npm: its version, SHA-512 (hex) and size (0 when unknown). */
data class OpenCodeRelease(val version: String, val digest: String, val size: Long)

object LocalServerArtifacts {
    private const val DEBIAN_ROOTFS_SHA256 = "48fb00926fe468d83ca04ee6775f36350d17e0f328dfcb03aadb5de0c52ae3f6"

    /**
     * Debian 13 (trixie) slim for arm64, from Debian's own docker-debian-artifacts build. The same
     * bytes are the `debian:trixie-slim` image layer, so Docker registries (and their mirrors in
     * China) serve it by digest too.
     */
    val debianRootfs = LocalServerArtifact(
        name = "debian-trixie-slim-arm64.tar.gz",
        urls = listOf(
            "https://raw.githubusercontent.com/debuerreotype/docker-debian-artifacts/" +
                "657d5664bd8e7d6833fa48225b8110774cc17666/trixie/slim/oci/blobs/rootfs.tar.gz",
            "https://registry-1.docker.io/v2/library/debian/blobs/sha256:$DEBIAN_ROOTFS_SHA256",
            "https://docker.1ms.run/v2/library/debian/blobs/sha256:$DEBIAN_ROOTFS_SHA256",
        ),
        algorithm = "SHA-256",
        digest = DEBIAN_ROOTFS_SHA256,
        size = 30_198_034,
    )

    /** Registry mirrors reachable from China, tried before the others with China mirrors on. */
    private val chinaRegistryMirrors = listOf("https://docker.1ms.run", "https://docker.m.daocloud.io")

    fun debianRootfs(chinaMirrors: Boolean): LocalServerArtifact {
        if (!chinaMirrors) return debianRootfs
        val mirrored = chinaRegistryMirrors.map { "$it/v2/library/debian/blobs/sha256:$DEBIAN_ROOTFS_SHA256" }
        return debianRootfs.copy(urls = (mirrored + debianRootfs.urls).distinct())
    }

    /** Debian's archive in China (Tsinghua TUNA). Plain HTTP like deb.debian.org: apt checks signatures. */
    const val CHINA_APT_MIRROR = "http://mirrors.tuna.tsinghua.edu.cn"
    const val DEBIAN_APT = "http://deb.debian.org"

    const val OPENCODE_VERSION = "2.4.3"

    private val npmRegistries = listOf("https://registry.npmjs.org", "https://registry.npmmirror.com")

    /** The OpenCode 2 CLI for linux-arm64 (glibc), as npm publishes it: the version this build installs. */
    val opencode = opencode(
        OPENCODE_VERSION,
        // npm's integrity `sha512-oDzDRdet9y+pKrhp…` as hex.
        digest = "a03cc345d7adf72fa92ab8692a96cbc418228e8db54269eb5f28f9169919602ae709afef53526af5d543243a57d62820338be7d1345bc14bc4e02ce5c7081c80",
        size = 127_961_794,
    )

    /** Only OpenCode 2 speaks the API this app uses. */
    const val OPENCODE_MAJOR = 2

    private fun registries(chinaMirrors: Boolean) = if (chinaMirrors) npmRegistries.reversed() else npmRegistries

    fun opencode(version: String, digest: String, size: Long, chinaMirrors: Boolean = false) = LocalServerArtifact(
        name = "opencode-cli-linux-arm64-$version.tgz",
        urls = registries(chinaMirrors).map { "$it/@opencode/cli-linux-arm64/-/cli-linux-arm64-$version.tgz" },
        algorithm = "SHA-512",
        digest = digest,
        size = size,
    )

    /** npm's `latest` for the package: its version, integrity and (on npmmirror) size. */
    fun opencodeLatestURLs(chinaMirrors: Boolean): List<String> = registries(chinaMirrors).map { "$it/@opencode/cli-linux-arm64/latest" }

    /** Time zones where the mirrors in China are the default. */
    val chinaTimeZones = setOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Chungking", "Asia/Harbin", "Asia/Urumqi", "Asia/Kashgar", "PRC")

    /** Orders versions like `2.10.1` numerically; pre-release suffixes are ignored. */
    fun compareVersions(a: String, b: String): Int {
        fun parts(version: String) = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val left = parts(a)
        val right = parts(b)
        for (i in 0 until maxOf(left.size, right.size)) {
            val compared = left.getOrElse(i) { 0 }.compareTo(right.getOrElse(i) { 0 })
            if (compared != 0) return compared
        }
        return 0
    }

    /** npm's `sha512-<base64>` integrity as lowercase hex, or null for another algorithm. */
    fun sha512Hex(integrity: String): String? {
        val encoded = integrity.split(' ').firstOrNull { it.startsWith("sha512-") }?.removePrefix("sha512-") ?: return null
        val bytes = try { java.util.Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return null }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Debian packages opencode's tools expect: git, ripgrep, TLS roots and a few basics. */
    val aptPackages = listOf("ca-certificates", "git", "ripgrep", "curl", "procps", "less", "openssh-client", "xz-utils")
}
