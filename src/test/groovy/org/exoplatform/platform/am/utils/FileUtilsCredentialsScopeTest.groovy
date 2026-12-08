/*
 * This file is part of the Meeds project (https://meeds.io/).
 * Copyright (C) 2026 Meeds Association
 * contact@meeds.io
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 3 of the License, or (at your option) any later version.
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
package org.exoplatform.platform.am.utils

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import org.exoplatform.platform.am.UnitTestsSpecification
import spock.lang.Unroll

import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import java.nio.file.Files
import java.security.KeyStore

/**
 * Checks which hosts receive the credentials set with the addonsmgr.auth.* properties when
 * {@link FileUtils#downloadFile} downloads, against in-process HTTP and HTTPS servers on the loopback interface.
 */
class FileUtilsCredentialsScopeTest extends UnitTestsSpecification {

  private static final List<String> AUTH_PROPERTIES = ["type", "username", "password", "token"].collect { "addonsmgr.auth." + it }

  private static final String EXPECTED_AUTHORIZATION = "Basic " + Base64.encoder.encodeToString("testuser:testpass".bytes)

  private static final char[] KEYSTORE_PASSWORD = "changeit".toCharArray()

  private static final String CLEARTEXT_WARNING = "The catalog is served over http:"

  /** Servers started by the test, stopped by cleanup */
  List<HttpServer> servers = []
  /** Requests received by the servers: the Host header, the path and the Authorization header (null when none was sent) */
  List<Map<String, String>> received = Collections.synchronizedList(new ArrayList<Map<String, String>>())
  List<File> downloads = []
  /** What the logger of FileUtils printed: the writer of the console it holds is replaced for the test */
  ByteArrayOutputStream logged = new ByteArrayOutputStream()
  PrintWriter initialLogWriter
  File keystoreDirectory
  SSLSocketFactory initialSocketFactory
  HostnameVerifier initialHostnameVerifier

  def setup() {
    AUTH_PROPERTIES.each { System.clearProperty(it) }
    System.setProperty("addonsmgr.auth.type", "basic")
    System.setProperty("addonsmgr.auth.username", "testuser")
    System.setProperty("addonsmgr.auth.password", "testpass")
    initialSocketFactory = HttpsURLConnection.defaultSSLSocketFactory
    initialHostnameVerifier = HttpsURLConnection.defaultHostnameVerifier
    FileUtils.cleartextWarningShown = false
    initialLogWriter = Console.get().@_out
    Console.get().@_out = new PrintWriter(logged, true)
  }

  def cleanup() {
    servers.each { it.stop(0) }
    AUTH_PROPERTIES.each { System.clearProperty(it) }
    downloads.each { it.delete() }
    keystoreDirectory?.deleteDir()
    HttpsURLConnection.defaultSSLSocketFactory = initialSocketFactory
    HttpsURLConnection.defaultHostnameVerifier = initialHostnameVerifier
    Console.get().@_out = initialLogWriter
  }

  private static InetSocketAddress loopback() {
    new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)
  }

  /** Starts an HTTP server that serves "content" on every path but "/redirect", which answers a 302 to the url given by `redirectTo` */
  private HttpServer startHttpServer(Closure<String> redirectTo = null) {
    HttpServer server = HttpServer.create(loopback(), 0)
    register(server, redirectTo)
    server.start()
    servers << server
    server
  }

  /** Starts an HTTPS server with a self-signed certificate for localhost; the JVM-wide HTTPS client defaults are set to trust it */
  private HttpsServer startHttpsServer(Closure<String> redirectTo = null) {
    if (!keystoreDirectory) {
      keystoreDirectory = Files.createTempDirectory("am-credentials-scope").toFile()
    }
    File keystoreFile = new File(keystoreDirectory, "keystore.p12")
    if (!keystoreFile.exists()) {
      Process keytool = new ProcessBuilder(
          new File(System.getProperty("java.home"), "bin/keytool").absolutePath,
          "-genkeypair", "-alias", "am-test", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
          "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
          "-storetype", "PKCS12", "-keystore", keystoreFile.absolutePath,
          "-storepass", new String(KEYSTORE_PASSWORD), "-keypass", new String(KEYSTORE_PASSWORD))
          .redirectErrorStream(true).start()
      String output = keytool.inputStream.text
      assert keytool.waitFor() == 0: "keytool failed: ${output}"
    }
    KeyStore keyStore = KeyStore.getInstance("PKCS12")
    keystoreFile.withInputStream { keyStore.load(it, KEYSTORE_PASSWORD) }
    KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.defaultAlgorithm)
    keyManagers.init(keyStore, KEYSTORE_PASSWORD)
    TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.defaultAlgorithm)
    trustManagers.init(keyStore)
    SSLContext sslContext = SSLContext.getInstance("TLS")
    sslContext.init(keyManagers.keyManagers, trustManagers.trustManagers, null)

    HttpsServer server = HttpsServer.create(loopback(), 0)
    server.httpsConfigurator = new HttpsConfigurator(sslContext)
    register(server, redirectTo)
    server.start()
    servers << server
    HttpsURLConnection.defaultSSLSocketFactory = sslContext.socketFactory
    // the certificate names localhost, not 127.0.0.1
    HttpsURLConnection.defaultHostnameVerifier = { String host, session -> "localhost" == host } as HostnameVerifier
    server
  }

  private void register(HttpServer server, Closure<String> redirectTo) {
    server.createContext("/") { HttpExchange exchange ->
      received << [host: exchange.requestHeaders.getFirst("Host"),
                   path: exchange.requestURI.path,
                   authorization: exchange.requestHeaders.getFirst("Authorization")]
      if (exchange.requestURI.path == "/redirect") {
        exchange.responseHeaders.add("Location", redirectTo.call())
        exchange.sendResponseHeaders(302, -1)
        exchange.close()
      } else {
        byte[] body = "content".bytes
        exchange.sendResponseHeaders(200, body.length)
        exchange.responseBody.withCloseable { it.write(body) }
      }
    }
  }

  private File newDownloadFile() {
    File file = File.createTempFile("credentials-scope", ".bin")
    downloads << file
    file
  }

  private static String localhost(HttpServer server, String path) {
    "${server instanceof HttpsServer ? 'https' : 'http'}://localhost:${server.address.port}${path}"
  }

  private static String loopbackAddress(HttpServer server, String path) {
    "${server instanceof HttpsServer ? 'https' : 'http'}://127.0.0.1:${server.address.port}${path}"
  }

  private Map<String, String> requestFor(String hostHeader, String path) {
    received.find { it.host == hostHeader && it.path == path }
  }

  def "[AM_AUTH_10] The credentials are sent to the host of the catalog"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("add-on archive", localhost(server, "/addon.zip"), dest, new URL(localhost(server, "/catalog")))
    then:
    dest.text == "content"
    requestFor("localhost:${server.address.port}", "/addon.zip").authorization == EXPECTED_AUTHORIZATION
  }

  def "[AM_AUTH_10] The credentials are sent to the url of a download that names no catalog"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("catalog", localhost(server, "/catalog"), dest)
    then:
    dest.text == "content"
    requestFor("localhost:${server.address.port}", "/catalog").authorization == EXPECTED_AUTHORIZATION
  }

  def "[AM_AUTH_11] The credentials are not sent to the host of an add-on download that is not the catalog's host"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when: "the catalog is on localhost and the add-on's downloadUrl on 127.0.0.1, which is the same server under another name"
    FileUtils.downloadFile("add-on archive", loopbackAddress(server, "/addon.zip"), dest, new URL(localhost(server, "/catalog")))
    then: "the add-on is downloaded, and the request carries no Authorization header"
    dest.text == "content"
    requestFor("127.0.0.1:${server.address.port}", "/addon.zip").authorization == null
  }

  def "[AM_AUTH_11] The credentials are not sent to another port of the catalog's host"() {
    setup:
    HttpServer catalogServer = startHttpServer()
    HttpServer otherServer = startHttpServer()
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("add-on archive", localhost(otherServer, "/addon.zip"), dest, new URL(localhost(catalogServer, "/catalog")))
    then:
    dest.text == "content"
    requestFor("localhost:${otherServer.address.port}", "/addon.zip").authorization == null
  }

  /**
   * Pins the behaviour of a redirect that keeps the scheme, which the credentials must not follow to another host. The
   * JDK follows it inside the connection and drops the Authorization header: the check of
   * {@link FileUtils#mayApplyCredentials} does not run for the second request, so this test passes whatever it answers.
   * The scheme-changing redirects, which the download loop follows itself, are the [AM_AUTH_12] tests.
   */
  def "[AM_AUTH_11] A redirect that keeps the scheme to another host does not carry the credentials"() {
    setup:
    HttpServer server
    server = startHttpServer { loopbackAddress(server, "/addon.zip") }
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("add-on archive", localhost(server, "/redirect"), dest)
    then:
    dest.text == "content"
    requestFor("localhost:${server.address.port}", "/redirect").authorization == EXPECTED_AUTHORIZATION
    requestFor("127.0.0.1:${server.address.port}", "/addon.zip").authorization == null
  }

  def "[AM_AUTH_12] The credentials are not sent over http when the catalog is served over https"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when: "an add-on's downloadUrl is an http url on the very host and port of an https catalog: only the scheme tells them apart"
    FileUtils.downloadFile("add-on archive", localhost(server, "/addon.zip"), dest, new URL("https://localhost:${server.address.port}/catalog"))
    then:
    dest.text == "content"
    requestFor("localhost:${server.address.port}", "/addon.zip").authorization == null
  }

  def "[AM_AUTH_12] An https download that answers a redirect to http sends the credentials to the https host only"() {
    setup:
    HttpServer httpServer = startHttpServer()
    HttpsServer httpsServer = startHttpsServer { localhost(httpServer, "/addon.zip") }
    File dest = newDownloadFile()
    when: "the JDK does not follow an https to http redirect: the download loop opens the url that Location names (the two test servers have two ports: the scheme rule alone is pinned by the test above)"
    FileUtils.downloadFile("catalog", localhost(httpsServer, "/redirect"), dest)
    then: "the first hop is authenticated, the http hop is not, and the file is still downloaded"
    dest.text == "content"
    requestFor("localhost:${httpsServer.address.port}", "/redirect").authorization == EXPECTED_AUTHORIZATION
    requestFor("localhost:${httpServer.address.port}", "/addon.zip").authorization == null
  }

  def "[AM_AUTH_12] A redirect from http to https on the catalog's host and port keeps the credentials"() {
    setup:
    HttpsServer httpsServer = startHttpsServer()
    HttpServer httpServer = startHttpServer { localhost(httpsServer, "/addon.zip") }
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("catalog", localhost(httpServer, "/redirect"), dest, new URL("http://localhost:${httpsServer.address.port}/catalog"))
    then: "the test servers cannot share a port: the catalog is at the https server's port, over http, and the redirect reaches it over https"
    dest.text == "content"
    requestFor("localhost:${httpsServer.address.port}", "/addon.zip").authorization == EXPECTED_AUTHORIZATION
  }

  def "[AM_AUTH_16] A catalog served over http gets the credentials, with one warning that names the scheme"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when: "the catalog, then an add-on archive on its host, are downloaded"
    FileUtils.downloadFile("catalog", localhost(server, "/catalog"), dest)
    FileUtils.downloadFile("add-on archive", localhost(server, "/addon.zip"), dest, new URL(localhost(server, "/catalog")))
    then:
    requestFor("localhost:${server.address.port}", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("localhost:${server.address.port}", "/addon.zip").authorization == EXPECTED_AUTHORIZATION
    logged.toString().count(CLEARTEXT_WARNING) == 1
    // the warning names the scheme, no host, port or url
    !logged.toString().readLines().find { it.contains(CLEARTEXT_WARNING) }.with { it.contains("localhost") || it.contains("//") }
  }

  def "[AM_AUTH_16] A catalog served over https gets no warning about http"() {
    setup:
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when: "the add-on archive is on an http url of the host and port of an https catalog"
    FileUtils.downloadFile("add-on archive", localhost(server, "/addon.zip"), dest, new URL("https://localhost:${server.address.port}/catalog"))
    then:
    !logged.toString().contains(CLEARTEXT_WARNING)
  }

  def "[AM_AUTH_16] Nothing warns about http when no credentials are set"() {
    setup:
    AUTH_PROPERTIES.each { System.clearProperty(it) }
    HttpServer server = startHttpServer()
    File dest = newDownloadFile()
    when:
    FileUtils.downloadFile("catalog", localhost(server, "/catalog"), dest)
    then:
    !logged.toString().contains(CLEARTEXT_WARNING)
    !logged.toString().contains("WARN")
  }

  @Unroll
  def "[AM_AUTH_13] Credentials for #catalog #verb #target"() {
    expect:
    FileUtils.mayApplyCredentials(catalog == null ? null : new URL(catalog), new URL(target)) == allowed
    where:
    catalog                          | target                              | allowed
    "https://nexus.corp/catalog"     | "https://nexus.corp/a/addon.zip"    | true
    "https://nexus.corp/catalog"     | "https://NEXUS.Corp/a/addon.zip"    | true
    "HTTPS://nexus.corp/catalog"     | "https://nexus.corp:443/addon.zip"  | true
    "https://nexus.corp:8443/catalog"| "https://nexus.corp:8443/addon.zip" | true
    "http://nexus.corp/catalog"      | "http://nexus.corp/addon.zip"       | true
    "http://nexus.corp/catalog"      | "https://nexus.corp/addon.zip"      | true
    "http://nexus.corp:8081/catalog" | "https://nexus.corp:8081/addon.zip" | true
    "https://nexus.corp/catalog"     | "http://nexus.corp/addon.zip"       | false
    "https://nexus.corp/catalog"     | "https://other.corp/addon.zip"      | false
    "https://nexus.corp/catalog"     | "https://evil.nexus.corp/addon.zip" | false
    "https://nexus.corp/catalog"     | "https://nexus.corp.evil.com/a.zip" | false
    "https://nexus.corp/catalog"     | "https://nexus.corp@evil.com/a.zip" | false
    "https://nexus.corp/catalog"     | "https://nexus.corp:8443/a.zip"     | false
    "http://nexus.corp:8081/catalog" | "https://nexus.corp/addon.zip"      | false
    "http://nexus.corp/catalog"      | "http://nexus.corp:8080/addon.zip"  | false
    "https://nexus.corp/catalog"     | "file:///tmp/addon.zip"             | false
    "http://nexus.corp/catalog"      | "ftp://nexus.corp/addon.zip"        | false
    "file:///opt/am/catalog.json"    | "https://nexus.corp/addon.zip"      | false
    "file://nexus.corp/catalog.json" | "https://nexus.corp/addon.zip"      | false
    null                             | "https://nexus.corp/addon.zip"      | false
    verb = allowed ? "reach" : "do not reach"
  }
}
