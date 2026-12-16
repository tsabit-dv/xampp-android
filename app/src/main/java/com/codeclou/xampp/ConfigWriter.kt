package com.codeclou.xampp

import android.system.Os
import java.io.File
import java.security.SecureRandom
import java.util.TimeZone

/**
 * Generates the Apache, PHP, MariaDB and phpMyAdmin configuration. Called on every start so
 * the files always match the baked-in prefix; user data (htdocs, mysql-data) is never touched
 * except for the welcome page on an empty htdocs.
 */
object ConfigWriter {

    /** Document root used by the last writeAll(), so the UI can tell when Apache needs a restart. */
    @Volatile var docRoot = ""
        private set

    fun writeAll() {
        val htdocs = Paths.htdocs()
        listOf(
            Paths.HOME, Paths.INTERNAL_HTDOCS, Paths.CONF, Paths.LOGS, Paths.TMP,
            "${Paths.PREFIX}/var/run/apache2", "${Paths.PREFIX}/var/log/apache2",
            "${Paths.PREFIX}/var/lib/phpmyadmin/tmp", "${Paths.PREFIX}/var/lib/phpmyadmin/sessions",
            "${Paths.PREFIX}/var/lib/phpmyadmin/uploads", "${Paths.PREFIX}/etc/phpmyadmin",
        ).forEach { File(it).mkdirs() }
        // The socket path must stay short (sun_path limit is 108 bytes); TMP is well below that.
        Os.chmod(Paths.TMP, 0b111_000_000)

        if (htdocs == Paths.SHARED_HTDOCS) migrateInternalHtdocs()

        File(Paths.HTTPD_CONF).writeText(httpdConf(htdocs))
        File(Paths.PHP_INI).writeText(phpIni())
        File(Paths.MY_CNF).writeText(myCnf())
        File(Paths.PMA_CONFIG).writeText(phpMyAdminConfig())
        writeWelcomePage(htdocs)
        docRoot = htdocs
    }

    /** One-time copy of a site built before the move, so nothing is lost. The internal copy stays as a backup. */
    private fun migrateInternalHtdocs() {
        val shared = File(Paths.SHARED_HTDOCS)
        val internal = File(Paths.INTERNAL_HTDOCS)
        if (shared.list()?.isNotEmpty() == true || internal.list()?.isNotEmpty() != true) return
        internal.copyRecursively(shared, overwrite = false)
    }

    private fun httpdConf(htdocs: String): String {
        val p = Paths.PREFIX
        return """
ServerRoot "$p"
ServerName localhost
# Loopback only: phpMyAdmin is reachable with an empty root password, never expose it to the LAN.
Listen 127.0.0.1:${Paths.HTTP_PORT}
PidFile "$p/var/run/apache2/httpd.pid"
Mutex file:$p/var/run/apache2 default

# libphp.so is not thread safe, so prefork is required (the stock config uses worker).
LoadModule mpm_prefork_module libexec/apache2/mod_mpm_prefork.so
<IfModule mpm_prefork_module>
    # Android's phantom-process killer ("Trimming phantom processes") SIGKILLs every native child of
    # the app once the device-wide limit is exceeded, and this Infinix has max_phantom_processes=8.
    # Budget: 1 mariadbd + 1 httpd parent + at most 5 workers = 7, one spare for short-lived helpers.
    StartServers 2
    MinSpareServers 2
    MaxSpareServers 3
    MaxRequestWorkers 5
    MaxConnectionsPerChild 1000
</IfModule>

KeepAlive On
MaxKeepAliveRequests 200
KeepAliveTimeout 1
HostnameLookups Off
EnableSendfile Off
# The shared document root is a FUSE mount; read files instead of mapping them.
EnableMMAP Off

LoadModule authn_file_module libexec/apache2/mod_authn_file.so
LoadModule authn_core_module libexec/apache2/mod_authn_core.so
LoadModule authz_host_module libexec/apache2/mod_authz_host.so
LoadModule authz_groupfile_module libexec/apache2/mod_authz_groupfile.so
LoadModule authz_user_module libexec/apache2/mod_authz_user.so
LoadModule authz_core_module libexec/apache2/mod_authz_core.so
LoadModule access_compat_module libexec/apache2/mod_access_compat.so
LoadModule auth_basic_module libexec/apache2/mod_auth_basic.so
LoadModule reqtimeout_module libexec/apache2/mod_reqtimeout.so
LoadModule filter_module libexec/apache2/mod_filter.so
LoadModule mime_module libexec/apache2/mod_mime.so
LoadModule log_config_module libexec/apache2/mod_log_config.so
LoadModule env_module libexec/apache2/mod_env.so
LoadModule headers_module libexec/apache2/mod_headers.so
LoadModule setenvif_module libexec/apache2/mod_setenvif.so
LoadModule unixd_module libexec/apache2/mod_unixd.so
LoadModule autoindex_module libexec/apache2/mod_autoindex.so
LoadModule negotiation_module libexec/apache2/mod_negotiation.so
LoadModule dir_module libexec/apache2/mod_dir.so
LoadModule alias_module libexec/apache2/mod_alias.so
LoadModule rewrite_module libexec/apache2/mod_rewrite.so
LoadModule php_module libexec/apache2/libphp.so

<Directory />
    AllowOverride None
    Require all denied
</Directory>

DocumentRoot "$htdocs"
<Directory "$htdocs">
    Options Indexes FollowSymLinks
    AllowOverride All
    Require all granted
</Directory>

DirectoryIndex index.php index.html
<FilesMatch "\.php$">
    SetHandler application/x-httpd-php
</FilesMatch>
<Files ".ht*">
    Require all denied
</Files>

ErrorLog "$p/var/log/apache2/error_log"
LogLevel warn
# %D = time to serve the request in microseconds, to see what is slow in the saved log
LogFormat "%h %t \"%r\" %>s %b %Dus" timed
CustomLog "$p/var/log/apache2/access_log" timed

TypesConfig etc/apache2/mime.types
AddType application/x-compress .Z
AddType application/x-gzip .gz .tgz

Include etc/apache2/conf.d/phpmyadmin.conf
""".trimStart()
    }

    private fun phpIni(): String {
        val tz = TimeZone.getDefault().id
        return """
[PHP]
engine = On
short_open_tag = Off
memory_limit = 256M
max_execution_time = 60
error_reporting = E_ALL & ~E_DEPRECATED & ~E_STRICT
display_errors = On
log_errors = On
error_log = ${Paths.LOGS}/php_errors.log
post_max_size = 128M
upload_max_filesize = 128M
file_uploads = On
upload_tmp_dir = ${Paths.TMP}
sys_temp_dir = ${Paths.TMP}
default_charset = "UTF-8"

realpath_cache_size = 4096K
realpath_cache_ttl = 600

[opcache]
opcache.enable = 1
opcache.memory_consumption = 64
opcache.interned_strings_buffer = 8
opcache.max_accelerated_files = 10000
; 0 = check file timestamps on every request, so edits from a file manager show up at once
opcache.revalidate_freq = 0

[Date]
date.timezone = "$tz"

[Session]
session.save_path = "${Paths.TMP}"

[mysqlnd]
mysqli.default_socket = ${Paths.SOCKET}
pdo_mysql.default_socket = ${Paths.SOCKET}
""".trimStart()
    }

    private fun myCnf(): String = """
[client]
socket=${Paths.SOCKET}
port=${Paths.DB_PORT}

[mysqld]
# no basedir= here: mariadb-install-db reads this group and would mis-join the path
datadir=${Paths.MYSQL_DATA}
socket=${Paths.SOCKET}
port=${Paths.DB_PORT}
bind-address=127.0.0.1
pid-file=${Paths.mariadbPid.path}
tmpdir=${Paths.TMP}
lc-messages-dir=${Paths.PREFIX}/share/mariadb
log-error=${Paths.DB_ERROR_LOG}
skip-name-resolve
character-set-server=utf8mb4
collation-server=utf8mb4_general_ci
max_connections=40
innodb_buffer_pool_size=64M
innodb_use_native_aio=0
performance_schema=OFF
""".trimStart()

    private fun phpMyAdminConfig(): String {
        val secretFile = File(Paths.CONF, "blowfish.secret")
        if (!secretFile.isFile || secretFile.readText().length < 32) {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            secretFile.writeText(bytes.joinToString("") { "%02x".format(it) })
        }
        val secret = secretFile.readText().trim()
        val v = "${Paths.PREFIX}/var/lib/phpmyadmin"
        return """
<?php
declare(strict_types=1);
${'$'}cfg['blowfish_secret'] = '$secret';
${'$'}i = 0;
${'$'}i++;
${'$'}cfg['Servers'][${'$'}i]['auth_type'] = 'cookie';
${'$'}cfg['Servers'][${'$'}i]['host'] = 'localhost';
${'$'}cfg['Servers'][${'$'}i]['socket'] = '${Paths.SOCKET}';
${'$'}cfg['Servers'][${'$'}i]['compress'] = false;
${'$'}cfg['Servers'][${'$'}i]['AllowNoPassword'] = true;
${'$'}cfg['UploadDir'] = '$v/uploads';
${'$'}cfg['SaveDir'] = '$v/uploads';
${'$'}cfg['TempDir'] = '$v/tmp';
${'$'}cfg['VersionCheck'] = false;
""".trimStart()
    }

    private fun writeWelcomePage(dir: String) {
        val htdocs = File(dir)
        if (htdocs.list()?.any { !it.startsWith(".") } == true) return
        File(htdocs, "index.php").writeText(
            """
<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>It works</title>
<style>body{font-family:sans-serif;max-width:40rem;margin:2rem auto;padding:0 1rem}code{background:#eee;padding:.1em .3em}</style>
</head><body>
<h1>It works!</h1>
<p>Apache + PHP <?= htmlspecialchars(PHP_VERSION) ?> running on Android.</p>
<ul>
  <li><a href="/phpmyadmin/">phpMyAdmin</a> (user <code>root</code>, empty password)</li>
  <li>Document root: <code><?= htmlspecialchars(${'$'}_SERVER['DOCUMENT_ROOT']) ?></code></li>
</ul>
</body></html>
""".trimStart()
        )
    }
}
