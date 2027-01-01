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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RecoveredProcessSupervisorTest {
  private static final String PROVIDER =
      RecoveredProcessSupervisor.providerIdentityForTesting("node-a", "boot-a", "scope-a");

  @Test
  void providerHandleTerminatesExactProcessEvenWithoutThriftEndpoint() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    try {
      ProcessHandle handle = process.toHandle();
      String providerHandle = RecoveredProcessSupervisor.localHandleForTesting(
          PROVIDER, handle.pid(),
          handle.info().startInstant().orElseThrow().toEpochMilli());

      assertTrue(RecoveredProcessSupervisor.terminateForTesting(
          providerHandle, 5_000, PROVIDER));
      assertFalse(process.isAlive());
    } finally {
      process.destroyForcibly();
    }
  }

  @Test
  void staleHandleNeverKillsPidReplacement() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    try {
      String staleHandle =
          RecoveredProcessSupervisor.localHandleForTesting(
              PROVIDER, process.pid(), 0);

      assertTrue(RecoveredProcessSupervisor.terminateForTesting(
          staleHandle, 100, PROVIDER));
      assertTrue(process.isAlive());
    } finally {
      process.destroyForcibly();
      process.waitFor();
    }
  }

  @Test
  void foreignProviderIdentityNeverKillsLocalProcess() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    try {
      ProcessHandle processHandle = process.toHandle();
      String localHandle = RecoveredProcessSupervisor.localHandleForTesting(
          PROVIDER, processHandle.pid(),
          processHandle.info().startInstant().orElseThrow().toEpochMilli());
      String foreignProvider = RecoveredProcessSupervisor.providerIdentityForTesting(
          "node-b", "boot-a", "scope-a");
      String foreignHandle = RecoveredProcessSupervisor.localHandleForTesting(
          foreignProvider, processHandle.pid(),
          processHandle.info().startInstant().orElseThrow().toEpochMilli());

      assertFalse(RecoveredProcessSupervisor.terminateForTesting(
          foreignHandle, 100, PROVIDER));
      assertTrue(process.isAlive());
    } finally {
      process.destroyForcibly();
      process.waitFor();
    }
  }

  @Test
  void sameNodeRebootProvesOldProcessGoneWithoutTouchingReusedPid() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    try {
      String previousBoot = RecoveredProcessSupervisor.providerIdentityForTesting(
          "node-a", "boot-before-reboot", "scope-before-reboot");
      String oldHandle = RecoveredProcessSupervisor.localHandleForTesting(
          previousBoot, process.pid(),
          process.toHandle().info().startInstant().orElseThrow().toEpochMilli());

      assertTrue(RecoveredProcessSupervisor.terminateForTesting(
          oldHandle, 100, PROVIDER));
      assertTrue(RecoveredProcessSupervisor.isExactProcessTerminated(oldHandle, PROVIDER));
      assertTrue(process.isAlive());
    } finally {
      process.destroyForcibly();
      process.waitFor();
    }
  }

  @Test
  void sameBootDifferentPidNamespaceRemainsFailClosed() throws Exception {
    Process process = new ProcessBuilder("sh", "-c", "exec sleep 30").start();
    try {
      String foreignScope = RecoveredProcessSupervisor.providerIdentityForTesting(
          "node-a", "boot-a", "scope-b");
      String foreignHandle = RecoveredProcessSupervisor.localHandleForTesting(
          foreignScope, process.pid(),
          process.toHandle().info().startInstant().orElseThrow().toEpochMilli());

      assertFalse(RecoveredProcessSupervisor.terminateForTesting(
          foreignHandle, 100, PROVIDER));
      assertFalse(RecoveredProcessSupervisor.isExactProcessTerminated(
          foreignHandle, PROVIDER));
      assertTrue(process.isAlive());
    } finally {
      process.destroyForcibly();
      process.waitFor();
    }
  }
}
