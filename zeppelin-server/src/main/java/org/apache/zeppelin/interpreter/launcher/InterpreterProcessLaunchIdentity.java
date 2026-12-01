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

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

import org.apache.commons.lang3.StringUtils;

/** Durable, non-secret identity of one exact provider-observed interpreter incarnation. */
public final class InterpreterProcessLaunchIdentity {
  public static final String LOCAL_PROCESS = "local-process";
  public static final String DOCKER_CONTAINER = "docker-container";
  public static final String KUBERNETES_POD = "kubernetes-pod";
  public static final String YARN_APPLICATION = "yarn-application";
  public static final String EXISTING_PROCESS_IDENTITY_ENV_PREFIX =
      "ZEPPELIN_INTERPRETER_PROVIDER_IDENTITY_GROUP_";

  private final String provider;
  private final String interpreterGroupId;
  private final String incarnationId;
  private final String locator;
  private final String providerAuthority;

  /**
   * Source-compatible constructor for external callers. An unbound identity can be inspected but
   * is deliberately ineligible for durable admission or authoritative restart reconciliation.
   */
  public InterpreterProcessLaunchIdentity(String provider,
                                          String interpreterGroupId,
                                          String incarnationId,
                                          String locator) {
    this(provider, interpreterGroupId, incarnationId, locator, null);
  }

  public InterpreterProcessLaunchIdentity(String provider,
                                          String interpreterGroupId,
                                          String incarnationId,
                                          String locator,
                                          String providerAuthority) {
    if (StringUtils.isAnyBlank(provider, interpreterGroupId, incarnationId, locator)
        || provider.length() > 128 || interpreterGroupId.length() > 512
        || incarnationId.length() > 512 || locator.length() > 4096
        || containsControl(provider) || containsControl(interpreterGroupId)
        || containsControl(incarnationId) || containsControl(locator)) {
      throw new IllegalArgumentException("Interpreter launch identity is invalid");
    }
    this.provider = provider;
    this.interpreterGroupId = interpreterGroupId;
    this.incarnationId = incarnationId;
    this.locator = locator;
    this.providerAuthority = providerAuthority;
  }

  private static boolean containsControl(String value) {
    return value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\t') >= 0;
  }

  public String getProvider() {
    return provider;
  }

  public String getInterpreterGroupId() {
    return interpreterGroupId;
  }

  public String getIncarnationId() {
    return incarnationId;
  }

  public String getLocator() {
    return locator;
  }

  public String getProviderAuthority() {
    return providerAuthority;
  }

  public boolean hasProviderAuthority() {
    return isValidProviderAuthority(provider, providerAuthority);
  }

  public static boolean isValidProviderAuthority(String provider, String authority) {
    return StringUtils.isNotBlank(provider) && authority != null
        && authority.matches("authority-v1:" + java.util.regex.Pattern.quote(provider)
            + ":[A-Za-z0-9_-]{43}");
  }

  /** Creates a non-secret digest binding a locator to one configured provider authority. */
  public static String providerAuthority(String provider, String... components) {
    if (StringUtils.isBlank(provider) || components == null || components.length == 0) {
      throw new IllegalArgumentException("Interpreter provider authority is incomplete");
    }
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update("zeppelin-interpreter-provider-authority-v1".getBytes(
          StandardCharsets.UTF_8));
      digest.update((byte) 0);
      digest.update(provider.getBytes(StandardCharsets.UTF_8));
      for (String component : components) {
        if (StringUtils.isBlank(component) || containsControl(component)) {
          throw new IllegalArgumentException("Interpreter provider authority is incomplete");
        }
        digest.update((byte) 0);
        digest.update(component.getBytes(StandardCharsets.UTF_8));
      }
      return "authority-v1:" + provider + ":"
          + Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /** Stable non-secret authority for local PIDs on this host. */
  public static String localProviderAuthority() {
    List<String> hostComponents = new ArrayList<>();
    try {
      InetAddress local = InetAddress.getLocalHost();
      hostComponents.add(local.getCanonicalHostName());
      boolean machineIdentityFound = false;
      for (String candidate : new String[] {"/etc/machine-id", "/var/lib/dbus/machine-id"}) {
        Path path = Path.of(candidate);
        if (Files.isRegularFile(path) && Files.size(path) <= 256) {
          String machineId = Files.readString(path, StandardCharsets.UTF_8).trim();
          if (machineId.matches("[A-Za-z0-9_-]{8,128}")) {
            hostComponents.add("machine-id:" + machineId);
            machineIdentityFound = true;
            break;
          }
        }
      }
      Enumeration<NetworkInterface> interfaces = machineIdentityFound
          ? null : NetworkInterface.getNetworkInterfaces();
      if (interfaces != null) {
        while (interfaces.hasMoreElements()) {
          NetworkInterface network = interfaces.nextElement();
          if (network.isLoopback() || network.isVirtual()) {
            continue;
          }
          byte[] address = network.getHardwareAddress();
          if (address != null && address.length > 0) {
            StringBuilder encoded = new StringBuilder();
            for (byte value : address) {
              encoded.append(String.format("%02x", value & 0xff));
            }
            hostComponents.add(encoded.toString());
          }
        }
      }
    } catch (Exception e) {
      throw new IllegalStateException("Local provider authority is unavailable", e);
    }
    Collections.sort(hostComponents);
    if (hostComponents.isEmpty()) {
      throw new IllegalStateException("Local provider authority is unavailable");
    }
    return providerAuthority(LOCAL_PROCESS, String.join("|", hostComponents));
  }

  public static String providerForLocator(String locator) {
    if (locator == null) {
      return null;
    }
    if (locator.startsWith("local:") || locator.startsWith("local-group:")) {
      return LOCAL_PROCESS;
    }
    if (locator.startsWith("docker:") || locator.startsWith("docker-name:")) {
      return DOCKER_CONTAINER;
    }
    if (locator.startsWith("k8s:") || locator.startsWith("k8s-name:")
        || locator.startsWith("k8s-first-pending:")
        || locator.startsWith("k8s-partial:")
        || locator.startsWith("k8s-partial-pending:")
        || locator.startsWith("k8s-resource-pending:")
        || locator.startsWith("k8s-secret-pending:")) {
      return KUBERNETES_POD;
    }
    if (locator.startsWith("yarn:") || locator.startsWith("yarn-allocated:")
        || locator.startsWith("yarn-staging:") || locator.startsWith("yarn-submitting:")) {
      return YARN_APPLICATION;
    }
    return null;
  }

  public static boolean isValidLocator(String provider, String locator) {
    if (!StringUtils.equals(provider, providerForLocator(locator))) {
      return false;
    }
    if (DOCKER_CONTAINER.equals(provider)) {
      return locator.matches("docker:[0-9a-f]{12,64}")
          || locator.matches("docker-name:[a-z0-9][a-z0-9_.-]{0,127}:"
              + "[0-9a-fA-F-]{36}");
    }
    if (KUBERNETES_POD.equals(provider)) {
      return locator.matches("k8s:[a-z0-9.-]{1,253}:[a-z0-9.-]{1,253}:"
          + "[A-Za-z0-9_.-]{1,256}:[a-z0-9.-]{1,253}"
          + "(?::[A-Za-z0-9_-]{1,2800})?")
          || locator.matches("k8s-name:[a-z0-9.-]{1,253}:[a-z0-9.-]{1,253}:"
              + "[0-9a-fA-F-]{36}:[a-z0-9.-]{1,253}")
          || locator.matches("k8s-first-pending:[a-z0-9.-]{1,253}:"
              + "[a-z0-9.-]{1,253}:[0-9a-fA-F-]{36}:[a-z0-9.-]{1,253}:"
              + "[A-Za-z0-9_-]{1,1024}")
          || locator.matches("k8s-partial(?:-pending)?:[a-z0-9.-]{1,253}:"
              + "[a-z0-9.-]{1,253}:[A-Za-z0-9_-]{1,2800}")
          || locator.matches("k8s-resource-pending:[a-z0-9.-]{1,253}:"
              + "[a-z0-9.-]{1,253}:[A-Za-z0-9_.-]{1,256}:[a-z0-9.-]{1,253}:"
              + "[A-Za-z0-9_-]{1,2800}")
          || locator.matches("k8s-secret-pending:[a-z0-9.-]{1,253}:"
              + "[a-z0-9.-]{1,253}:[A-Za-z0-9_.-]{1,256}:[a-z0-9.-]{1,253}:"
              + "[A-Za-z0-9_-]{1,2800}");
    }
    if (YARN_APPLICATION.equals(provider)) {
      return locator.matches(
          "yarn:application_[0-9]+_[0-9]+:appattempt_[0-9]+_[0-9]+_[0-9]+")
          || locator.matches("yarn-allocated:application_[0-9]+_[0-9]+")
          || locator.matches("yarn-staging:application_[0-9]+_[0-9]+")
          || locator.matches("yarn-submitting:application_[0-9]+_[0-9]+");
    }
    if (!LOCAL_PROCESS.equals(provider)) {
      return false;
    }
    String[] parts = locator.split(":", -1);
    try {
      if (parts.length == 4 && "local".equals(parts[0])) {
        int nano = Integer.parseInt(parts[3]);
        return Long.parseLong(parts[1]) > 0 && Long.parseLong(parts[2]) > 0
            && nano >= 0 && nano <= 999_999_999;
      }
      if (parts.length == 5 && "local-group".equals(parts[0])) {
        long leaderPid = Long.parseLong(parts[1]);
        int nano = Integer.parseInt(parts[3]);
        long processGroupId = Long.parseLong(parts[4]);
        return leaderPid > 0 && Long.parseLong(parts[2]) > 0
            && nano >= 0 && nano <= 999_999_999 && processGroupId == leaderPid;
      }
      return false;
    } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
      return false;
    }
  }

  public static String existingProcessIdentityEnvironmentVariable(String groupId) {
    StringBuilder variable = new StringBuilder(EXISTING_PROCESS_IDENTITY_ENV_PREFIX);
    for (byte value : groupId.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
      variable.append(Character.forDigit((value >>> 4) & 15, 16));
      variable.append(Character.forDigit(value & 15, 16));
    }
    return variable.toString();
  }
}
