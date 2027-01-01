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

package org.apache.zeppelin.interpreter.recovery;

import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap;

/** Provider-level termination for recovery records created by the standard local launcher. */
public final class RecoveredProcessSupervisor {
  private RecoveredProcessSupervisor() {
  }

  public static String createLocalHandle(ProcessHandle process) {
    return TerminalProcessBootstrap.createLocalProcessHandle(process);
  }

  static String localHandleForTesting(long pid, long startMillis) {
    return localHandle(currentProviderIdentity(), pid, startMillis);
  }

  static String providerIdentityForTesting(
      String stableNodeIdentity, String bootGeneration, String executionScope) {
    return "local-provider-v3~" + stableNodeIdentity + "~" + bootGeneration + "~"
        + executionScope;
  }

  static String localHandleForTesting(
      String providerIdentity, long pid, long startMillis) {
    return localHandle(providerIdentity, pid, startMillis);
  }

  private static String localHandle(String providerIdentity, long pid, long startMillis) {
    String stableNode = TerminalProcessBootstrap.stableNodeIdentity(providerIdentity);
    String boot = TerminalProcessBootstrap.bootGeneration(providerIdentity);
    String scope = TerminalProcessBootstrap.executionScope(providerIdentity);
    return stableNode == null || boot == null || scope == null ? null
        : "local-process-v3:" + stableNode + ":" + boot + ":" + scope + ":" + pid
            + ":" + startMillis;
  }

  public static boolean terminate(String providerHandle, long timeoutMillis) throws IOException {
    return terminate(providerHandle, timeoutMillis, currentProviderIdentity());
  }

  static boolean terminateForTesting(
      String providerHandle, long timeoutMillis, String providerIdentity) throws IOException {
    return terminate(providerHandle, timeoutMillis, providerIdentity);
  }

  private static boolean terminate(
      String providerHandle, long timeoutMillis, String providerIdentity) throws IOException {
    String recordedProviderIdentity =
        TerminalProcessBootstrap.providerIdentityFromHandle(providerHandle);
    if (recordedProviderIdentity == null || providerIdentity == null) {
      return false;
    }
    if (TerminalProcessBootstrap.isSameStableNodeAfterReboot(
        recordedProviderIdentity, providerIdentity)) {
      // A boot generation cannot retain a local PID, listener, or JVM from the previous boot.
      // Do not inspect or signal a PID that may have been reused in the new generation.
      return true;
    }
    if (!providerIdentity.equals(recordedProviderIdentity)) {
      return false;
    }

    long pid = TerminalProcessBootstrap.pidFromHandle(providerHandle);
    long expectedStartMillis = TerminalProcessBootstrap.startMillisFromHandle(providerHandle);
    if (pid < 0 || expectedStartMillis < 0) {
      return false;
    }

    Optional<ProcessHandle> candidate = ProcessHandle.of(pid);
    if (!candidate.isPresent()) {
      return true;
    }
    ProcessHandle process = candidate.get();
    Instant actualStart = process.info().startInstant().orElse(null);
    if (actualStart == null) {
      return false;
    }
    if (actualStart.toEpochMilli() != expectedStartMillis) {
      // PID reuse: the exact recorded process is already gone. Never kill the replacement.
      return true;
    }

    process.destroy();
    if (awaitExit(process, timeoutMillis)) {
      return true;
    }
    process.destroyForcibly();
    return awaitExit(process, timeoutMillis);
  }

  public static boolean isExactProcessTerminated(String providerHandle) {
    return isExactProcessTerminated(providerHandle, currentProviderIdentity());
  }

  static boolean isExactProcessTerminated(
      String providerHandle, String providerIdentity) {
    String recordedProviderIdentity =
        TerminalProcessBootstrap.providerIdentityFromHandle(providerHandle);
    if (providerIdentity == null || recordedProviderIdentity == null) {
      return false;
    }
    if (TerminalProcessBootstrap.isSameStableNodeAfterReboot(
        recordedProviderIdentity, providerIdentity)) {
      return true;
    }
    if (!providerIdentity.equals(recordedProviderIdentity)) {
      return false;
    }
    try {
      long pid = TerminalProcessBootstrap.pidFromHandle(providerHandle);
      long expectedStartMillis = TerminalProcessBootstrap.startMillisFromHandle(providerHandle);
      if (pid < 0 || expectedStartMillis < 0) {
        return false;
      }
      Optional<ProcessHandle> candidate = ProcessHandle.of(pid);
      if (!candidate.isPresent()) {
        return true;
      }
      ProcessHandle process = candidate.get();
      Instant actualStart = process.info().startInstant().orElse(null);
      return actualStart != null
          && (actualStart.toEpochMilli() != expectedStartMillis || !process.isAlive());
    } catch (NumberFormatException e) {
      return false;
    }
  }

  public static String currentProviderIdentity() {
    return TerminalProcessBootstrap.currentProviderIdentity();
  }

  static String providerIdentityFromHandle(String providerHandle) {
    return TerminalProcessBootstrap.providerIdentityFromHandle(providerHandle);
  }

  private static boolean awaitExit(ProcessHandle process, long timeoutMillis) throws IOException {
    try {
      process.onExit().get(timeoutMillis, TimeUnit.MILLISECONDS);
      return !process.isAlive();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while stopping recovered interpreter process", e);
    } catch (ExecutionException e) {
      throw new IOException("Unable to observe recovered interpreter process termination", e);
    } catch (TimeoutException e) {
      return false;
    }
  }
}
