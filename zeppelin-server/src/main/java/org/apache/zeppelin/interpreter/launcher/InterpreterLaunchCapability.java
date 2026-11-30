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

/** Side-effect-free result used before an interpreter process factory is invoked. */
public final class InterpreterLaunchCapability {
  public enum Decision {
    SUPPORTED,
    PROVIDER_ADAPTER_REQUIRED,
    RELEASE_BLOCKING_PRODUCT_DECISION
  }

  private final boolean supported;
  private final String provider;
  private final String reason;
  private final Decision decision;
  private final String compatibilityFeature;

  private InterpreterLaunchCapability(boolean supported,
                                      String provider,
                                      String reason,
                                      Decision decision,
                                      String compatibilityFeature) {
    this.supported = supported;
    this.provider = provider;
    this.reason = reason;
    this.decision = decision;
    this.compatibilityFeature = compatibilityFeature;
  }

  public static InterpreterLaunchCapability supported(String provider) {
    return new InterpreterLaunchCapability(
        true, provider, null, Decision.SUPPORTED, null);
  }

  public static InterpreterLaunchCapability unsupported(String reason) {
    return new InterpreterLaunchCapability(
        false, null, reason, Decision.PROVIDER_ADAPTER_REQUIRED, null);
  }

  /** Records a supported topology that cannot be removed by a security patch alone. */
  public static InterpreterLaunchCapability releaseBlockingDecision(
      String feature, String reason) {
    if (feature == null || feature.isBlank()) {
      throw new IllegalArgumentException("Compatibility feature identifier is required");
    }
    return new InterpreterLaunchCapability(
        false, null, reason, Decision.RELEASE_BLOCKING_PRODUCT_DECISION, feature);
  }

  public boolean isSupported() {
    return supported;
  }

  public String getProvider() {
    return provider;
  }

  public String getReason() {
    return reason;
  }

  public Decision getDecision() {
    return decision;
  }

  public String getCompatibilityFeature() {
    return compatibilityFeature;
  }

  public void requireSupported() throws IOException {
    if (!supported) {
      String message = reason == null
          ? "Interpreter launcher does not support reserved secure launch" : reason;
      if (decision == Decision.RELEASE_BLOCKING_PRODUCT_DECISION) {
        message = "Release-blocking product decision for "
            + compatibilityFeature + ": " + message;
      }
      throw new IOException(message);
    }
  }
}
