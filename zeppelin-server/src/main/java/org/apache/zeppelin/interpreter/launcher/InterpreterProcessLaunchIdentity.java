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

  public InterpreterProcessLaunchIdentity(String provider,
                                          String interpreterGroupId,
                                          String incarnationId,
                                          String locator) {
    if (StringUtils.isAnyBlank(provider, interpreterGroupId, incarnationId, locator)
        || provider.length() > 128 || interpreterGroupId.length() > 512
        || incarnationId.length() > 512 || locator.length() > 2048
        || containsControl(provider) || containsControl(interpreterGroupId)
        || containsControl(incarnationId) || containsControl(locator)) {
      throw new IllegalArgumentException("Interpreter launch identity is invalid");
    }
    this.provider = provider;
    this.interpreterGroupId = interpreterGroupId;
    this.incarnationId = incarnationId;
    this.locator = locator;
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

  public static String providerForLocator(String locator) {
    if (locator == null) {
      return null;
    }
    if (locator.startsWith("local:")) {
      return LOCAL_PROCESS;
    }
    if (locator.startsWith("docker:")) {
      return DOCKER_CONTAINER;
    }
    if (locator.startsWith("k8s:")) {
      return KUBERNETES_POD;
    }
    if (locator.startsWith("yarn:")) {
      return YARN_APPLICATION;
    }
    return null;
  }

  public static boolean isValidLocator(String provider, String locator) {
    if (!StringUtils.equals(provider, providerForLocator(locator))) {
      return false;
    }
    if (DOCKER_CONTAINER.equals(provider)) {
      return locator.matches("docker:[0-9a-f]{12,64}");
    }
    if (KUBERNETES_POD.equals(provider)) {
      return locator.matches("k8s:[a-z0-9.-]{1,253}:[a-z0-9.-]{1,253}:"
          + "[A-Za-z0-9_.-]{1,256}:[a-z0-9.-]{1,253}");
    }
    if (YARN_APPLICATION.equals(provider)) {
      return locator.matches(
          "yarn:application_[0-9]+_[0-9]+:appattempt_[0-9]+_[0-9]+_[0-9]+");
    }
    if (!LOCAL_PROCESS.equals(provider)
        || !locator.matches("local:[1-9][0-9]*:[1-9][0-9]*:[0-9]{1,9}")) {
      return false;
    }
    String[] parts = locator.split(":", -1);
    try {
      int nano = Integer.parseInt(parts[3]);
      return parts.length == 4 && Long.parseLong(parts[1]) > 0
          && Long.parseLong(parts[2]) > 0 && nano >= 0 && nano <= 999_999_999;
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
