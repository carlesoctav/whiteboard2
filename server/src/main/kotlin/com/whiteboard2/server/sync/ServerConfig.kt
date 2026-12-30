package com.whiteboard2.server.sync

import com.whiteboard2.synccore.CryptoUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

data class ServerConfig(
    val bindHost: String,
    val bindPort: Int,
    val dataDir: File,
    val publicOrigin: String,
    val mcpPat: String,
    val adminPassword: String,
    val hmacSecret: String,
    val defaultTenantId: String = DEFAULT_TENANT_ID,
    val defaultVaultId: String = DEFAULT_VAULT_ID,
    /** The Typst program, which checks the texts that the AI writes. */
    val typstBinary: String = "typst",
) {
    val controlPlaneDbFile: File get() = File(dataDir, "sync-control.sqlite")
    val vaultsDir: File get() = File(dataDir, "vaults")
    val blobsDir: File get() = File(dataDir, "blobs")
    val cacheDir: File get() = File(dataDir, "cache")

    companion object {
        const val DEFAULT_BIND_HOST = "127.0.0.1"
        const val DEFAULT_BIND_PORT = 8080
        const val DEFAULT_PUBLIC_ORIGIN = "http://127.0.0.1:8080"
        const val DEFAULT_TENANT_ID = "default"
        const val DEFAULT_VAULT_ID = "0000000000000000000000000000000000000000000000000000000000000001"

        fun fromEnv(env: Map<String, String> = System.getenv()): ServerConfig {
            val dataDirPath = env["WB2_DATA_DIR"]
                ?: "${System.getProperty("user.home")}/.local/state/wb2-server"
            val dataDir = File(dataDirPath).apply { mkdirs() }
            val hmac = env["WB2_HMAC_SECRET"]?.takeIf { it.isNotBlank() } ?: loadOrCreateHmacSecret(dataDir)
            return ServerConfig(
                bindHost = env["WB2_BIND_HOST"] ?: DEFAULT_BIND_HOST,
                bindPort = env["WB2_BIND_PORT"]?.toInt() ?: DEFAULT_BIND_PORT,
                dataDir = dataDir,
                publicOrigin = (env["WB2_PUBLIC_ORIGIN"] ?: DEFAULT_PUBLIC_ORIGIN).trimEnd('/'),
                mcpPat = env["WB2_MCP_PAT"] ?: "",
                adminPassword = env["WB2_ADMIN_PASSWORD"] ?: "",
                hmacSecret = hmac,
                defaultTenantId = env["WB2_DEFAULT_TENANT_ID"] ?: DEFAULT_TENANT_ID,
                defaultVaultId = env["WB2_DEFAULT_VAULT_ID"] ?: DEFAULT_VAULT_ID,
                typstBinary = env["WB2_TYPST"]?.takeIf { it.isNotBlank() } ?: "typst",
            )
        }

        private fun loadOrCreateHmacSecret(dataDir: File): String {
            val file = File(dataDir, "hmac.secret")
            if (file.isFile) {
                val existing = file.readText().trim()
                if (existing.isNotEmpty()) return existing
            }
            val generated = CryptoUtil.randomHex(32)
            file.writeText(generated)
            runCatching {
                Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString("rw-------"))
            }
            return generated
        }
    }
}
