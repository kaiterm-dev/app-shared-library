@file:OptIn(kotlinx.cinterop.BetaInteropApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.kaiterm.shared.database

import kotlinx.cinterop.*
import mariadb.*
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.posix.SHUT_RDWR
import platform.posix.shutdown

class AppleDatabaseResult(
    private val columns: List<String>,
    private val rows: List<List<String>>,
    val affectedRows: Long,
    val insertId: Long,
    val warningCount: Int
) {
    val columnCount: Int get() = columns.size
    fun format(vertical: Boolean, elapsed: String): String = DatabaseResultFormatter.format(columns, rows, vertical, elapsed)
}

class AppleDatabaseResults(private val values: List<AppleDatabaseResult>) {
    val count: Int get() = values.size
    fun get(index: Int): AppleDatabaseResult = values[index]
}

class AppleDatabaseException(message: String) : Exception(message)

class AppleDatabaseConnection private constructor(private var handle: CPointer<MYSQL>?, private val certificatePath: String?) {
    @Throws(AppleDatabaseException::class)
    fun execute(sql: String): AppleDatabaseResults = memScoped {
        val mysql = handle ?: throw AppleDatabaseException("Database connection is closed.")
        if (mysql_real_query(mysql, sql, sql.encodeToByteArray().size.convert()) != 0) throw databaseError(mysql)
        val results = mutableListOf<AppleDatabaseResult>()
        do {
            results += readResult(mysql)
            if (mysql_more_results(mysql) == 0.toByte()) break
            if (mysql_next_result(mysql) != 0) throw databaseError(mysql)
        } while (true)
        AppleDatabaseResults(results)
    }

    private fun readResult(mysql: CPointer<MYSQL>): AppleDatabaseResult = memScoped {
        val columnCount = mysql_field_count(mysql).toInt()
        if (columnCount == 0) return@memScoped AppleDatabaseResult(emptyList(), emptyList(), mysql_affected_rows(mysql).toLong(), mysql_insert_id(mysql).toLong(), mysql_warning_count(mysql).toInt())
        val result = mysql_store_result(mysql) ?: throw databaseError(mysql)
        try {
            val fields = checkNotNull(mysql_fetch_fields(result))
            val columns = (0 until columnCount).map { fields[it].name?.toKString() ?: "" }
            val rows = mutableListOf<List<String>>()
            while (true) {
                val row = mysql_fetch_row(result) ?: break
                val lengths = checkNotNull(mysql_fetch_lengths(result))
                rows += (0 until columnCount).map { column ->
                    row[column]?.readBytes(lengths[column].toInt())?.decodeToString() ?: "NULL"
                }
            }
            AppleDatabaseResult(columns, rows, 0, 0, mysql_warning_count(mysql).toInt())
        } finally {
            mysql_free_result(result)
        }
    }

    @Throws(AppleDatabaseException::class)
    fun ping() {
        val mysql = handle ?: throw AppleDatabaseException("Database connection is closed.")
        if (mysql_ping(mysql) != 0) throw databaseError(mysql)
    }

    fun interrupt() {
        handle?.let { shutdown(mysql_get_socket(it), SHUT_RDWR) }
    }

    fun close() {
        handle?.let(::mysql_close)
        handle = null
        certificatePath?.let { platform.Foundation.NSFileManager.defaultManager.removeItemAtPath(it, null) }
    }

    companion object {
        @Throws(AppleDatabaseException::class)
        fun connect(host: String, port: Int, username: String, password: String, database: String, tlsMode: String, certificate: String, timeoutSeconds: Int): AppleDatabaseConnection = memScoped {
            val mysql = mysql_init(null) ?: throw AppleDatabaseException("Could not allocate a MariaDB connection.")
            var certificatePath: String? = null
            try {
                val timeout = alloc<UIntVar>(); timeout.value = timeoutSeconds.toUInt()
                mysql_options(mysql, MYSQL_OPT_CONNECT_TIMEOUT, timeout.ptr)
                mysql_options(mysql, MYSQL_OPT_READ_TIMEOUT, timeout.ptr)
                mysql_options(mysql, MYSQL_OPT_WRITE_TIMEOUT, timeout.ptr)
                val enforce = alloc<UByteVar>(); enforce.value = if (tlsMode == "disabled") 0u else 1u
                mysql_options(mysql, MYSQL_OPT_SSL_ENFORCE, enforce.ptr)
                val verify = alloc<UByteVar>(); verify.value = if (tlsMode == "verify") 1u else 0u
                mysql_options(mysql, MYSQL_OPT_SSL_VERIFY_SERVER_CERT, verify.ptr)
                if (tlsMode != "disabled") {
                    if (certificate.isNotEmpty()) {
                        certificatePath = "${NSTemporaryDirectory()}kaiterm-${NSUUID.UUID().UUIDString}.pem"
                        val bytes = certificate.encodeToByteArray()
                        bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()).writeToFile(certificatePath!!, true) }
                        mysql_ssl_set(mysql, null, null, certificatePath, null, null)
                    } else {
                        mysql_ssl_set(mysql, null, null, null, null, null)
                    }
                }
                if (mysql_real_connect(mysql, host, username, password, database.ifEmpty { null }, port.toUInt(), null, CLIENT_MULTI_STATEMENTS) == null) throw databaseError(mysql)
                AppleDatabaseConnection(mysql, certificatePath)
            } catch (error: Throwable) {
                mysql_close(mysql)
                certificatePath?.let { platform.Foundation.NSFileManager.defaultManager.removeItemAtPath(it, null) }
                throw if (error is AppleDatabaseException) error else AppleDatabaseException(error.message ?: "MariaDB connection failed.")
            }
        }

        private fun databaseError(mysql: CPointer<MYSQL>): AppleDatabaseException {
            val code = mysql_errno(mysql)
            val state = mysql_sqlstate(mysql)?.toKString() ?: "HY000"
            val message = mysql_error(mysql)?.toKString() ?: "Unknown MariaDB error."
            return AppleDatabaseException("ERROR $code ($state): $message")
        }
    }
}
