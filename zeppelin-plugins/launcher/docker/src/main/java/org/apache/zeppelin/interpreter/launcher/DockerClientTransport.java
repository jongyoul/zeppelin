/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.zeppelin.interpreter.launcher;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;

import com.spotify.docker.client.DefaultDockerClient;
import com.spotify.docker.client.DockerCertificates;
import com.spotify.docker.client.DockerCertificatesStore;
import com.spotify.docker.client.DockerClient;
import com.spotify.docker.client.exceptions.DockerCertificateException;
import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;

/** Immutable, prevalidated transport for authenticated Docker provider operations. */
final class DockerClientTransport {
  private final URI endpoint;
  private final DockerCertificatesStore certificates;
  private final String providerAuthorityComponent;

  private DockerClientTransport(URI endpoint, DockerCertificatesStore certificates,
                                String providerAuthorityComponent) {
    this.endpoint = endpoint;
    this.certificates = certificates;
    this.providerAuthorityComponent = providerAuthorityComponent;
  }

  static DockerClientTransport from(ZeppelinConfiguration configuration) throws IOException {
    String configuredEndpoint = configuration.getString(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_DOCKER_HOST);
    final URI endpoint;
    try {
      endpoint = URI.create(configuredEndpoint).normalize();
    } catch (IllegalArgumentException e) {
      throw new IOException("Docker provider endpoint is invalid", e);
    }
    String scheme = endpoint.getScheme() == null
        ? "" : endpoint.getScheme().toLowerCase(Locale.ROOT);
    if ("unix".equals(scheme)) {
      if (StringUtils.isBlank(endpoint.getPath()) || !Path.of(endpoint.getPath()).isAbsolute()
          || endpoint.getAuthority() != null || endpoint.getQuery() != null
          || endpoint.getFragment() != null) {
        throw new IOException("Docker Unix socket endpoint must use an absolute local path");
      }
      return new DockerClientTransport(endpoint, null,
          InterpreterProcessLaunchIdentity.localProviderAuthority());
    }
    if (!"https".equals(scheme) || StringUtils.isBlank(endpoint.getHost())
        || endpoint.getUserInfo() != null || endpoint.getQuery() != null
        || endpoint.getFragment() != null
        || (StringUtils.isNotEmpty(endpoint.getPath()) && !"/".equals(endpoint.getPath()))) {
      throw new IOException("Docker bootstrap credentials require a local Unix socket or "
          + "authenticated HTTPS provider endpoint; plaintext Docker TCP is not supported");
    }

    String configuredCertificatePath = configuration.getString(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_DOCKER_TLS_CERT_PATH);
    if (StringUtils.isBlank(configuredCertificatePath)) {
      throw new IOException("Authenticated Docker HTTPS requires zeppelin.docker.tls.cert.path");
    }
    Path certificatePath = Path.of(configuredCertificatePath);
    if (!certificatePath.isAbsolute()) {
      throw new IOException("Docker TLS certificate path must be absolute");
    }
    Path caCertificate = requireRegularCertificateFile(certificatePath.resolve("ca.pem"));
    requireRegularCertificateFile(certificatePath.resolve("cert.pem"));
    requireOwnerOnlyClientKey(certificatePath.resolve("key.pem"));
    try {
      DockerCertificates loadedCertificates = new DockerCertificates(certificatePath);
      DockerCertificatesStore verifiedCertificates = new DockerCertificatesStore() {
        @Override
        public SSLContext sslContext() {
          return loadedCertificates.sslContext();
        }

        @Override
        public HostnameVerifier hostnameVerifier() {
          return HttpsURLConnection.getDefaultHostnameVerifier();
        }
      };
      String authority = endpoint + "|ca-sha256:" + sha256(caCertificate);
      return new DockerClientTransport(endpoint, verifiedCertificates, authority);
    } catch (DockerCertificateException e) {
      throw new IOException("Unable to load pinned Docker CA and client certificates", e);
    }
  }

  DockerClient createClient() {
    return newBuilder().build();
  }

  DockerClient createClient(int timeoutMillis) {
    return newBuilder()
        .connectTimeoutMillis(timeoutMillis)
        .readTimeoutMillis(timeoutMillis)
        .build();
  }

  String providerAuthorityComponent() {
    return providerAuthorityComponent;
  }

  private DefaultDockerClient.Builder newBuilder() {
    DefaultDockerClient.Builder builder = DefaultDockerClient.builder().uri(endpoint);
    if (certificates != null) {
      builder.dockerCertificates(certificates);
    }
    return builder;
  }

  private static Path requireRegularCertificateFile(Path file) throws IOException {
    if (Files.isSymbolicLink(file)
        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Docker TLS material is not a regular file: " + file);
    }
    return file;
  }

  private static void requireOwnerOnlyClientKey(Path key) throws IOException {
    requireRegularCertificateFile(key);
    PosixFileAttributeView posix = Files.getFileAttributeView(
        key, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (posix == null) {
      org.apache.zeppelin.util.FileUtils.verifyOwnerOnlyFile(
          key, EnumSet.of(PosixFilePermission.OWNER_READ));
      return;
    }
    Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(
        key, LinkOption.NOFOLLOW_LINKS);
    if (!permissions.contains(PosixFilePermission.OWNER_READ)
        || permissions.stream().anyMatch(permission -> permission.name().startsWith("GROUP_")
            || permission.name().startsWith("OTHERS_"))) {
      throw new IOException("Docker TLS client key is not owner-only: " + key);
    }
    org.apache.zeppelin.util.FileUtils.verifyOwnerOnlyFile(key, permissions);
  }

  private static String sha256(Path file) throws IOException {
    long size = Files.size(file);
    if (size < 1 || size > 1024 * 1024) {
      throw new IOException("Docker CA certificate size is invalid");
    }
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
      StringBuilder encoded = new StringBuilder(digest.length * 2);
      for (byte value : digest) {
        encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
        encoded.append(Character.forDigit(value & 0x0f, 16));
      }
      return encoded.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is unavailable", e);
    }
  }
}
