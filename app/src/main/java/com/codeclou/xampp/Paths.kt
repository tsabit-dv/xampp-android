package com.codeclou.xampp

import java.io.File

/**
 * Every binary in the rootfs has this prefix baked in at build time (see the GitHub workflow),
 * so all paths here are absolute constants rather than Context.filesDir lookups.
 */
object Paths {
    const val PACKAGE = "com.codeclou.xampp"
    const val FILES = "/data/data/$PACKAGE/files"
    const val PREFIX = "$FILES/usr"

    const val HOME = "$FILES/home"
    const val HTDOCS = "$FILES/htdocs"
    const val MYSQL_DATA = "$FILES/mysql-data"
    const val CONF = "$FILES/conf"
    const val LOGS = "$FILES/logs"

    const val TMP = "$PREFIX/tmp"
    const val RUN = "$PREFIX/var/run"
    const val SOCKET = "$TMP/mysqld.sock"

    const val HTTP_PORT = 8080
    const val DB_PORT = 3306

    const val HTTPD_CONF = "$CONF/httpd.conf"
    const val MY_CNF = "$CONF/my.cnf"
    const val PHP_INI = "$PREFIX/etc/php.ini"
    const val PMA_CONFIG = "$PREFIX/etc/phpmyadmin/config.inc.php"

    const val APACHE_ERROR_LOG = "$PREFIX/var/log/apache2/error_log"
    const val DB_ERROR_LOG = "$LOGS/mariadb-error.log"
    const val APP_LOG = "$LOGS/app.log"

    val httpdPid get() = File("$RUN/apache2/httpd.pid")
    val mariadbPid get() = File("$TMP/mysqld.pid")

    /** Environment for every child process. */
    fun env(): Map<String, String> = mapOf(
        "PREFIX" to PREFIX,
        "HOME" to HOME,
        "TMPDIR" to TMP,
        "PATH" to "$PREFIX/bin:/system/bin",
        "LD_LIBRARY_PATH" to "$PREFIX/lib:$PREFIX/lib/aarch64-linux-android",
        "PHPRC" to "$PREFIX/etc",
        "LANG" to "en_US.UTF-8",
        "TZ" to (java.util.TimeZone.getDefault().id),
    )
}
