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
}
