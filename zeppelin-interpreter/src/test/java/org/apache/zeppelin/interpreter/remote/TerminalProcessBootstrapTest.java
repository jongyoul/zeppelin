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

package org.apache.zeppelin.interpreter.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TerminalProcessBootstrapTest {

  @TempDir
  Path temporaryDirectory;

  @Test
  void providerIdentityKeepsStableNodeBootAndScopeSeparate() {
    String identity = TerminalProcessBootstrap.currentProviderIdentity();
    org.junit.jupiter.api.Assumptions.assumeTrue(identity != null);

    assertNotNull(TerminalProcessBootstrap.stableNodeIdentity(identity));
    assertNotNull(TerminalProcessBootstrap.bootGeneration(identity));
    assertNotNull(TerminalProcessBootstrap.executionScope(identity));
    assertFalse(TerminalProcessBootstrap.isSameStableNodeAfterReboot(identity, identity));
  }

  @Test
  void launchReceiptIsBoundToExactProcessGeneration() throws Exception {
    Path receipt = temporaryDirectory.resolve("launch.receipt");
    String handle = TerminalProcessBootstrap.createLocalProcessHandle(ProcessHandle.current());
    org.junit.jupiter.api.Assumptions.assumeTrue(handle != null);
    Files.writeString(receipt, fields(
        "terminal-launch-receipt-v1", "process-a", "nonce-a", handle));

    assertEquals(handle, TerminalProcessBootstrap.readLaunchReceipt(
        receipt, "process-a", "nonce-a").getProviderHandle());
    assertThrows(IOException.class, () -> TerminalProcessBootstrap.readLaunchReceipt(
        receipt, "process-b", "nonce-a"));
    assertThrows(IOException.class, () -> TerminalProcessBootstrap.readLaunchReceipt(
        receipt, "process-a", "nonce-b"));
  }

  @Test
  void shutdownReceiptIsAbaSafeAcrossProcessAndProtocolGenerations() throws Exception {
    Path receipt = temporaryDirectory.resolve("shutdown.receipt");
    String handle = TerminalProcessBootstrap.createLocalProcessHandle(ProcessHandle.current());
    org.junit.jupiter.api.Assumptions.assumeTrue(handle != null);
    Files.writeString(receipt, fields(
        "terminal-shutdown-receipt-v1", "process-a", "nonce-a", handle,
        "terminal-auth-v2:protocol-a"));

    assertTrue(TerminalProcessBootstrap.isValidShutdownReceipt(
        receipt, "process-a", "nonce-a", handle, "terminal-auth-v2:protocol-a"));
    assertFalse(TerminalProcessBootstrap.isValidShutdownReceipt(
        receipt, "process-b", "nonce-a", handle, "terminal-auth-v2:protocol-a"));
    assertFalse(TerminalProcessBootstrap.isValidShutdownReceipt(
        receipt, "process-a", "nonce-b", handle, "terminal-auth-v2:protocol-a"));
    assertFalse(TerminalProcessBootstrap.isValidShutdownReceipt(
        receipt, "process-a", "nonce-a", handle, "terminal-auth-v2:protocol-b"));
  }

  @Test
  void launchHelperConsumesTransactionBeforeShellExec() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(
        TerminalProcessBootstrap.currentProviderIdentity() != null);
    BootstrapFiles files = prepare("process-a", "nonce-a");
    Process shell = helperProcess(files, "exec sleep 30").start();
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (!Files.isRegularFile(files.receipt) && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      TerminalProcessBootstrap.LaunchReceipt launchReceipt =
          TerminalProcessBootstrap.readLaunchReceipt(
              files.receipt, "process-a", "nonce-a");
      TerminalProcessBootstrap.LaunchRecovery recovery =
          TerminalProcessBootstrap.recoverLaunchTransaction(
              files.transaction, files.lock, files.receipt, "process-a", "nonce-a");

      assertEquals(shell.pid(),
          TerminalProcessBootstrap.pidFromHandle(launchReceipt.getProviderHandle()));
      assertTrue(recovery.wasSpawned());
      assertEquals(launchReceipt.getProviderHandle(), recovery.getProviderHandle());
      assertTrue(shell.isAlive());
    } finally {
      shell.destroyForcibly();
      shell.waitFor(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void recoveryRevokesRecordBeforeSpawnAndDelayedHelperCannotResurrect() throws Exception {
    BootstrapFiles files = prepare("process-a", "nonce-a");

    TerminalProcessBootstrap.LaunchRecovery recovery =
        TerminalProcessBootstrap.recoverLaunchTransaction(
            files.transaction, files.lock, files.receipt, "process-a", "nonce-a");
    Process delayedHelper = helperProcess(files, "exit 0").start();
    assertTrue(delayedHelper.waitFor(10, TimeUnit.SECONDS));
    String diagnostic = new String(
        delayedHelper.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);

    assertFalse(recovery.wasSpawned());
    assertFalse(Files.exists(files.receipt));
    assertTrue(delayedHelper.exitValue() != 0);
    assertFalse(diagnostic.contains(temporaryDirectory.toString()));
  }

  @Test
  void bootstrapReadFailureNeverIncludesProtectedPath() {
    Path missing = temporaryDirectory.resolve("sensitive-owner-only-location");

    IOException failure = assertThrows(IOException.class, () ->
        TerminalProcessBootstrap.readLaunchReceipt(missing, "process-a", "nonce-a"));

    assertFalse(failure.getMessage().contains(missing.toString()));
    assertEquals(0, failure.getSuppressed().length);
  }

  private BootstrapFiles prepare(String processIdentity, String nonce) throws Exception {
    BootstrapFiles files = new BootstrapFiles(
        temporaryDirectory.resolve(processIdentity + ".metadata"),
        temporaryDirectory.resolve(processIdentity + ".receipt"),
        temporaryDirectory.resolve(processIdentity + ".transaction"),
        temporaryDirectory.resolve(processIdentity + ".transaction.lock"));
    Files.createFile(files.lock);
    TerminalProcessBootstrap.writeLaunchMetadata(files.metadata, processIdentity, nonce);
    TerminalProcessBootstrap.prepareLaunchTransaction(
        files.transaction, files.lock, processIdentity, nonce);
    return files;
  }

  private ProcessBuilder helperProcess(BootstrapFiles files, String afterHelper) {
    ProcessBuilder builder = new ProcessBuilder(
        "sh", "-c",
        "\"$JAVA_BIN\" -cp \"$TEST_CLASSPATH\" "
            + TerminalProcessBootstrap.class.getName() + " && " + afterHelper);
    builder.environment().put("JAVA_BIN",
        Path.of(System.getProperty("java.home"), "bin", "java").toString());
    builder.environment().put("TEST_CLASSPATH", System.getProperty("java.class.path"));
    builder.environment().put(
        TerminalProcessBootstrap.LAUNCH_METADATA_FILE_ENV, files.metadata.toString());
    builder.environment().put(
        TerminalProcessBootstrap.LAUNCH_RECEIPT_FILE_ENV, files.receipt.toString());
    builder.environment().put(
        TerminalProcessBootstrap.LAUNCH_TRANSACTION_FILE_ENV, files.transaction.toString());
    builder.environment().put(
        TerminalProcessBootstrap.LAUNCH_TRANSACTION_LOCK_FILE_ENV, files.lock.toString());
    return builder;
  }

  private String fields(String... values) {
    String[] encoded = new String[values.length];
    for (int i = 0; i < values.length; i++) {
      encoded[i] = Base64.getUrlEncoder().withoutPadding().encodeToString(
          values[i].getBytes(StandardCharsets.UTF_8));
    }
    return String.join("\t", encoded) + "\n";
  }

  private static final class BootstrapFiles {
    private final Path metadata;
    private final Path receipt;
    private final Path transaction;
    private final Path lock;

    private BootstrapFiles(Path metadata, Path receipt, Path transaction, Path lock) {
      this.metadata = metadata;
      this.receipt = receipt;
      this.transaction = transaction;
      this.lock = lock;
    }
  }
}
