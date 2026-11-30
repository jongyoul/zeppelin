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

/** Side-effect-free result used before an explicit-session process factory is invoked. */
public final class InterpreterLaunchCapability {
  private final boolean supported;
  private final String provider;
  private final String reason;

  private InterpreterLaunchCapability(boolean supported, String provider, String reason) {
    this.supported = supported;
    this.provider = provider;
    this.reason = reason;
  }

  public static InterpreterLaunchCapability supported(String provider) {
    return new InterpreterLaunchCapability(true, provider, null);
  }

  public static InterpreterLaunchCapability unsupported(String reason) {
    return new InterpreterLaunchCapability(false, null, reason);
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

  public void requireSupported() throws IOException {
    if (!supported) {
      throw new IOException(reason == null
          ? "Interpreter launcher does not support reserved secure launch" : reason);
    }
  }
}
