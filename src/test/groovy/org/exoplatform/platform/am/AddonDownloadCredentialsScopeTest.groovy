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
package org.exoplatform.platform.am

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.exoplatform.platform.am.cli.CommandLineParser
import org.exoplatform.platform.am.cli.CommandLineParameters
import org.exoplatform.platform.am.settings.AddonsManagerSettings
import org.exoplatform.platform.am.settings.EnvironmentSettings
import org.exoplatform.platform.am.settings.PlatformSettings

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Checks that the downloads of the add-ons manager's own archive and of an add-on archive, which name their URL in a
 * catalog entry, send the credentials set with the addonsmgr.auth.* properties to the host of the catalog only, whether
 * the catalog is the one of the settings or the one given with --catalog.
 * The servers listen on the loopback interface: the catalog is named by "localhost" and a download on another host by
 * "127.0.0.1", which reaches the same server under a name that is not the catalog's.
 */
class AddonDownloadCredentialsScopeTest extends UnitTestsSpecification {

  private static final List<String> AUTH_PROPERTIES = ["type", "username", "password", "token"].collect { "addonsmgr.auth." + it }

  private static final String EXPECTED_AUTHORIZATION = "Basic " + Base64.encoder.encodeToString("testuser:testpass".bytes)

  HttpServer server
  /** Requests received: the Host header, the path and the Authorization header (null when none was sent) */
  List<Map<String, String>> received = Collections.synchronizedList(new ArrayList<Map<String, String>>())
  File home
  EnvironmentSettings env
  /** The JSON the server answers at /catalog */
  String catalogJson

  def setup() {
    AUTH_PROPERTIES.each { System.clearProperty(it) }
    System.setProperty("addonsmgr.auth.type", "basic")
    System.setProperty("addonsmgr.auth.username", "testuser")
    System.setProperty("addonsmgr.auth.password", "testpass")

    server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    server.createContext("/") { HttpExchange exchange ->
      received << [host: exchange.requestHeaders.getFirst("Host"),
                   path: exchange.requestURI.path,
                   authorization: exchange.requestHeaders.getFirst("Authorization")]
      byte[] body = exchange.requestURI.path == "/catalog" ? catalogJson.bytes : zip("addons-manager.zip" == exchange.requestURI.path.substring(1) ? "addons/addons-manager.jar" : "directory/")
      exchange.sendResponseHeaders(200, body.length)
      exchange.responseBody.withCloseable { it.write(body) }
    }
    server.start()

    home = Files.createTempDirectory("am-credentials-scope").toFile()
    PlatformSettings platform = Stub(PlatformSettings) {
      getHomeDirectory() >> home
      getWebappsDirectory() >> new File(home, "webapps")
      getDistributionType() >> "community"
      getAppServerType() >> PlatformSettings.AppServerType.TOMCAT
      getVersion() >> "7.3.0"
    }
    env = new EnvironmentSettings(new AddonsManagerSettings(), platform)
    // the add-ons manager library that is backed up before it is replaced
    new File(env.addonsDirectory, "addons-manager.jar").text = "library"
  }

  def cleanup() {
    server.stop(0)
    AUTH_PROPERTIES.each { System.clearProperty(it) }
    System.clearProperty("am.remoteCatalogUrl")
    home?.deleteDir()
  }

  private static byte[] zip(String entryName) {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream()
    new ZipOutputStream(bytes).withCloseable { ZipOutputStream out ->
      out.putNextEntry(new ZipEntry(entryName))
      if (!entryName.endsWith("/")) {
        out.write("content".bytes)
      }
      out.closeEntry()
    }
    bytes.toByteArray()
  }

  private String url(String host, String path) {
    "http://${host}:${server.address.port}${path}"
  }

  private Map<String, String> requestFor(String host, String path) {
    received.find { it.host == "${host}:${server.address.port}" && it.path == path }
  }

  private String catalogWithAddonsManager(String downloadHost) {
    """[{"id": "exo-addons-manager", "version": "999.0.0", "name": "Add-ons manager", "description": "The manager",
         "downloadUrl": "${url(downloadHost, '/addons-manager.zip')}", "vendor": "eXo", "license": "LGPLv3",
         "supportedDistributions": "community", "supportedApplicationServers": "tomcat", "compatibility": "[1.0.0,)"}]"""
  }

  private String catalogWithAddon(String downloadHost) {
    """[{"id": "foo-addon", "version": "1", "name": "Foo", "description": "An add-on",
         "downloadUrl": "${url(downloadHost, '/foo-addon-1.zip')}", "vendor": "eXo", "license": "LGPLv3",
         "supportedDistributions": "community", "supportedApplicationServers": "tomcat", "compatibility": "[1.0.0,)"}]"""
  }

  private void install(String... options) {
    CommandLineParameters parameters = new CommandLineParser("FAKE", 80).parse((["install", "foo-addon:1", "--no-cache", "-B"] + options.toList()) as String[])
    AddonInstallService.instance.installAddon(env, parameters.commandInstall, true)
  }

  def "[AM_AUTH_14] The credentials are sent to the host of the catalog to download the new add-ons manager"() {
    setup:
    catalogJson = catalogWithAddonsManager("localhost")
    when:
    AddonService.instance.loadAddons(env, new URL(url("localhost", "/catalog")), true, false, false, false)
    then: "the catalog and the archive it names, on the same host, are both authenticated"
    requestFor("localhost", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("localhost", "/addons-manager.zip").authorization == EXPECTED_AUTHORIZATION
    new File(env.addonsDirectory, "addons-manager.jar.new").exists()
  }

  def "[AM_AUTH_14] The credentials are not sent to another host than the catalog's to download the new add-ons manager"() {
    setup:
    catalogJson = catalogWithAddonsManager("127.0.0.1")
    when:
    AddonService.instance.loadAddons(env, new URL(url("localhost", "/catalog")), true, false, false, false)
    then: "the catalog is authenticated, the archive on another host is downloaded without the credentials"
    requestFor("localhost", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("127.0.0.1", "/addons-manager.zip").authorization == null
    new File(env.addonsDirectory, "addons-manager.jar.new").exists()
  }

  def "[AM_AUTH_15] The credentials are sent to the host of the catalog given with --catalog to download an add-on"() {
    setup:
    catalogJson = catalogWithAddon("localhost")
    when:
    install("--catalog=" + url("localhost", "/catalog"))
    then:
    requestFor("localhost", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("localhost", "/foo-addon-1.zip").authorization == EXPECTED_AUTHORIZATION
    new File(env.archivesDirectory, "foo-addon-1.zip").exists()
  }

  def "[AM_AUTH_15] The credentials are not sent to another host than the catalog's given with --catalog to download an add-on"() {
    setup:
    catalogJson = catalogWithAddon("127.0.0.1")
    when:
    install("--catalog=" + url("localhost", "/catalog"))
    then: "the add-on is installed from the archive on another host, downloaded without the credentials"
    requestFor("localhost", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("127.0.0.1", "/foo-addon-1.zip").authorization == null
    new File(env.archivesDirectory, "foo-addon-1.zip").exists()
  }

  def "[AM_AUTH_15] The credentials are not sent to another host than the catalog's of the settings to download an add-on"() {
    setup:
    System.setProperty("am.remoteCatalogUrl", url("localhost", "/catalog"))
    catalogJson = catalogWithAddon("127.0.0.1")
    when:
    install()
    then:
    requestFor("localhost", "/catalog").authorization == EXPECTED_AUTHORIZATION
    requestFor("127.0.0.1", "/foo-addon-1.zip").authorization == null
    new File(env.archivesDirectory, "foo-addon-1.zip").exists()
  }
}
