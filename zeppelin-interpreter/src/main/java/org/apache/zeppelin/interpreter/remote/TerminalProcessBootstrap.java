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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

/**
 * Owner-only bootstrap records exchanged between the standard launcher and the exact child JVM.
 *
 * <p>The registration key bytes are never put in argv, the child environment, logs, or an
 * interpreter context. The child environment does contain owner-only file locations. Those paths
 * are metadata, not credentials, and are visible to processes running as the same operating-system
 * user. Receipts contain no reusable authentication secret. Read failures are deliberately
 * reported without the protected absolute path.</p>
 */
public final class TerminalProcessBootstrap {
  public static final String REGISTRATION_KEY_FILE_ENV =
      "ZEPPELIN_INTERPRETER_REGISTRATION_KEY_FILE";
  public static final String LAUNCH_METADATA_FILE_ENV =
      "ZEPPELIN_INTERPRETER_LAUNCH_METADATA_FILE";
  public static final String LAUNCH_RECEIPT_FILE_ENV =
      "ZEPPELIN_INTERPRETER_LAUNCH_RECEIPT_FILE";
  public static final String LAUNCH_TRANSACTION_FILE_ENV =
      "ZEPPELIN_INTERPRETER_LAUNCH_TRANSACTION_FILE";
  public static final String LAUNCH_TRANSACTION_LOCK_FILE_ENV =
      "ZEPPELIN_INTERPRETER_LAUNCH_TRANSACTION_LOCK_FILE";
  public static final String SHUTDOWN_RECEIPT_FILE_ENV =
      "ZEPPELIN_INTERPRETER_SHUTDOWN_RECEIPT_FILE";

  private static final String METADATA_VERSION = "terminal-launch-metadata-v1";
  private static final String LAUNCH_RECEIPT_VERSION = "terminal-launch-receipt-v1";
  private static final String LAUNCH_TRANSACTION_VERSION = "terminal-launch-transaction-v1";
  private static final String SHUTDOWN_RECEIPT_VERSION = "terminal-shutdown-receipt-v1";
  private static final String PROVIDER_IDENTITY_PREFIX = "local-provider-v3~";
  private static final String LOCAL_HANDLE_PREFIX = "local-process-v3:";
  private static final Path MACHINE_ID = Path.of("/etc/machine-id");
  private static final Path DBUS_MACHINE_ID = Path.of("/var/lib/dbus/machine-id");
  private static final Path BOOT_ID = Path.of("/proc/sys/kernel/random/boot_id");
  private static final Path PID_NAMESPACE = Path.of("/proc/self/ns/pid");
  private static final Path CGROUP = Path.of("/proc/self/cgroup");

  private TerminalProcessBootstrap() {
  }

  /** Writes the launch receipt for the parent shell before that shell execs the interpreter JVM. */
  public static void main(String[] args) throws Exception {
    if (args.length != 0) {
      throw new IOException("Terminal launch receipt helper accepts no arguments");
    }
    ProcessHandle parent = ProcessHandle.current().parent().orElseThrow(
        () -> new IOException("Terminal launch receipt helper has no provider parent"));
    writeLaunchReceiptFromEnvironment(parent);
  }

  public static void writeLaunchMetadata(
      Path path, String processIdentity, String launchNonce) throws IOException {
    writeDurably(path, join(METADATA_VERSION, processIdentity, launchNonce));
  }

  public static void prepareLaunchTransaction(
      Path transactionPath, Path lockPath, String processIdentity, String launchNonce)
      throws IOException {
    try {
      if (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("Terminal launch transaction lock is unavailable");
      }
      writeTransaction(transactionPath, TransactionState.ACTIVE, processIdentity, launchNonce);
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to prepare terminal launch transaction");
    }
  }

  public static LaunchMetadata readLaunchMetadata(Path path) throws IOException {
    String[] fields = readFields(path, METADATA_VERSION, 3);
    return new LaunchMetadata(fields[1], fields[2]);
  }

  /** Called by the exact child JVM before it opens its callback endpoint. */
  public static LaunchReceipt writeLaunchReceiptFromEnvironment() throws IOException {
    return writeLaunchReceiptFromEnvironment(ProcessHandle.current());
  }

  private static LaunchReceipt writeLaunchReceiptFromEnvironment(ProcessHandle process)
      throws IOException {
    String metadataFile = System.getenv(LAUNCH_METADATA_FILE_ENV);
    String receiptFile = System.getenv(LAUNCH_RECEIPT_FILE_ENV);
    String transactionFile = System.getenv(LAUNCH_TRANSACTION_FILE_ENV);
    String transactionLockFile = System.getenv(LAUNCH_TRANSACTION_LOCK_FILE_ENV);
    if (isEmpty(metadataFile) && isEmpty(receiptFile)
        && isEmpty(transactionFile) && isEmpty(transactionLockFile)) {
      return null;
    }
    if (isEmpty(metadataFile) || isEmpty(receiptFile)
        || isEmpty(transactionFile) || isEmpty(transactionLockFile)) {
      throw new IOException("Incomplete terminal process bootstrap environment");
    }
    try {
      Path metadataPath = Path.of(metadataFile);
      Path receiptPath = Path.of(receiptFile);
      Path transactionPath = Path.of(transactionFile);
      Path transactionLockPath = Path.of(transactionLockFile);
      try (FileChannel channel = FileChannel.open(
          transactionLockPath, StandardOpenOption.WRITE);
           FileLock ignored = channel.lock()) {
        LaunchMetadata metadata = readLaunchMetadata(metadataPath);
        LaunchTransaction transaction = readTransaction(
            transactionPath, metadata.processIdentity, metadata.launchNonce);
        if (transaction.state == TransactionState.REVOKED) {
          throw new IOException("Terminal launch was revoked before provider start");
        }
        String providerHandle = createLocalProcessHandle(process);
        if (providerHandle == null) {
          throw new IOException("Unable to prove exact interpreter process identity");
        }
        LaunchReceipt receipt = new LaunchReceipt(
            metadata.processIdentity, metadata.launchNonce, providerHandle);
        if (transaction.state == TransactionState.CONSUMED) {
          LaunchReceipt existing = readLaunchReceipt(
              receiptPath, metadata.processIdentity, metadata.launchNonce);
          if (!constantTimeEquals(providerHandle, existing.providerHandle)) {
            throw new IOException("Terminal launch receipt belongs to another provider process");
          }
          return existing;
        }
        if (Files.isRegularFile(receiptPath, LinkOption.NOFOLLOW_LINKS)) {
          LaunchReceipt existing = readLaunchReceipt(
              receiptPath, metadata.processIdentity, metadata.launchNonce);
          if (!constantTimeEquals(providerHandle, existing.providerHandle)) {
            throw new IOException("Terminal launch receipt belongs to another provider process");
          }
          receipt = existing;
        } else {
          writeDurably(receiptPath, receipt.serialize());
        }
        // The receipt is durable before CONSUMED. Recovery holds the same lock, so it either
        // revokes ACTIVE before this helper proceeds or observes the exact receipted process.
        writeTransaction(
            transactionPath, TransactionState.CONSUMED,
            metadata.processIdentity, metadata.launchNonce);
        return receipt;
      }
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to complete terminal process bootstrap");
    }
  }

  /**
   * Resolves the pre-registration crash boundary without guessing a PID.
   *
   * <p>Recovery and the launcher helper serialize on {@code lockPath}. ACTIVE is durably changed
   * to REVOKED, which makes every delayed helper fail before exec. CONSUMED is accepted only with
   * the exact durable provider receipt that was written before that state transition.</p>
   */
  public static LaunchRecovery recoverLaunchTransaction(
      Path transactionPath, Path lockPath, Path receiptPath,
      String expectedProcessIdentity, String expectedLaunchNonce) throws IOException {
    try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.WRITE);
         FileLock ignored = channel.lock()) {
      LaunchTransaction transaction = readTransaction(
          transactionPath, expectedProcessIdentity, expectedLaunchNonce);
      if (transaction.state == TransactionState.ACTIVE) {
        writeTransaction(
            transactionPath, TransactionState.REVOKED,
            expectedProcessIdentity, expectedLaunchNonce);
        return LaunchRecovery.notStarted();
      }
      if (transaction.state == TransactionState.REVOKED) {
        return LaunchRecovery.notStarted();
      }
      LaunchReceipt receipt = readLaunchReceipt(
          receiptPath, expectedProcessIdentity, expectedLaunchNonce);
      return LaunchRecovery.spawned(receipt.providerHandle);
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to recover terminal launch transaction");
    }
  }

  public static LaunchReceipt readLaunchReceipt(
      Path path, String expectedProcessIdentity, String expectedLaunchNonce) throws IOException {
    String[] fields = readFields(path, LAUNCH_RECEIPT_VERSION, 4);
    LaunchReceipt receipt = new LaunchReceipt(fields[1], fields[2], fields[3]);
    if (!constantTimeEquals(expectedProcessIdentity, receipt.processIdentity)
        || !constantTimeEquals(expectedLaunchNonce, receipt.launchNonce)
        || providerIdentityFromHandle(receipt.providerHandle) == null) {
      throw new IOException("Terminal launch receipt does not match its durable launch intent");
    }
    return receipt;
  }

  /** Called only after all terminal listeners in the child have closed. */
  public static void writeShutdownReceiptFromEnvironment(
      LaunchReceipt launchReceipt, String protocolIdentity) throws IOException {
    String receiptFile = System.getenv(SHUTDOWN_RECEIPT_FILE_ENV);
    if (launchReceipt == null && isEmpty(receiptFile)) {
      return;
    }
    if (launchReceipt == null || isEmpty(receiptFile) || isEmpty(protocolIdentity)) {
      throw new IOException("Incomplete terminal shutdown receipt state");
    }
    try {
      writeDurably(Path.of(receiptFile), join(
          SHUTDOWN_RECEIPT_VERSION, launchReceipt.processIdentity, launchReceipt.launchNonce,
          launchReceipt.providerHandle, protocolIdentity));
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to persist terminal shutdown receipt");
    }
  }

  public static boolean isValidShutdownReceipt(
      Path path, String expectedProcessIdentity, String expectedLaunchNonce,
      String expectedProviderHandle, String expectedProtocolIdentity) throws IOException {
    try {
      if (path == null || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      String[] fields = readFields(path, SHUTDOWN_RECEIPT_VERSION, 5);
      return constantTimeEquals(expectedProcessIdentity, fields[1])
          && constantTimeEquals(expectedLaunchNonce, fields[2])
          && constantTimeEquals(expectedProviderHandle, fields[3])
          && constantTimeEquals(expectedProtocolIdentity, fields[4]);
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to verify terminal shutdown receipt");
    }
  }

  public static String consumeRegistrationKeyFromEnvironment() throws IOException {
    String fileName = System.getenv(REGISTRATION_KEY_FILE_ENV);
    if (isEmpty(fileName)) {
      return null;
    }
    try {
      Path path = Path.of(fileName);
      String key;
      try {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException("Interpreter registration bootstrap is not a regular file");
        }
        key = Files.readString(path, StandardCharsets.UTF_8).trim();
        if (key.isEmpty()) {
          throw new IOException("Interpreter registration bootstrap is empty");
        }
      } finally {
        Files.deleteIfExists(path);
      }
      return key;
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to consume interpreter registration bootstrap");
    }
  }

  public static String createLocalProcessHandle(ProcessHandle process) {
    Instant start = process == null ? null : process.info().startInstant().orElse(null);
    String[] provider = providerIdentityFields(currentProviderIdentity());
    if (start == null || provider == null) {
      return null;
    }
    return LOCAL_HANDLE_PREFIX + provider[0] + ":" + provider[1] + ":" + provider[2]
        + ":" + process.pid() + ":" + start.toEpochMilli();
  }

  /** Stable-node, boot-generation, and execution-scope identities, kept as separate components. */
  public static String currentProviderIdentity() {
    try {
      String machine = readIdentity(Files.isRegularFile(MACHINE_ID) ? MACHINE_ID : DBUS_MACHINE_ID);
      String boot = readIdentity(BOOT_ID);
      String pidNamespace = Files.readSymbolicLink(PID_NAMESPACE).toString().trim();
      String cgroup = readIdentity(CGROUP);
      if (machine.isEmpty() || boot.isEmpty()
          || pidNamespace.isEmpty() || cgroup.isEmpty()) {
        return null;
      }
      return providerIdentity(digest(machine), digest(boot), digest(pidNamespace, cgroup));
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  public static String providerIdentityFromHandle(String providerHandle) {
    String[] fields = handleFields(providerHandle);
    return fields == null ? null : providerIdentity(fields[0], fields[1], fields[2]);
  }

  public static String stableNodeIdentity(String providerIdentity) {
    String[] fields = providerIdentityFields(providerIdentity);
    return fields == null ? null : fields[0];
  }

  public static String bootGeneration(String providerIdentity) {
    String[] fields = providerIdentityFields(providerIdentity);
    return fields == null ? null : fields[1];
  }

  public static String executionScope(String providerIdentity) {
    String[] fields = providerIdentityFields(providerIdentity);
    return fields == null ? null : fields[2];
  }

  public static boolean isSameStableNodeAfterReboot(
      String previousProviderIdentity, String currentProviderIdentity) {
    String[] previous = providerIdentityFields(previousProviderIdentity);
    String[] current = providerIdentityFields(currentProviderIdentity);
    return previous != null && current != null
        && constantTimeEquals(previous[0], current[0])
        && !constantTimeEquals(previous[1], current[1]);
  }

  public static long pidFromHandle(String providerHandle) {
    String[] fields = handleFields(providerHandle);
    return fields == null ? -1 : Long.parseLong(fields[3]);
  }

  public static long startMillisFromHandle(String providerHandle) {
    String[] fields = handleFields(providerHandle);
    return fields == null ? -1 : Long.parseLong(fields[4]);
  }

  private static String providerIdentity(
      String stableNodeIdentity, String bootGeneration, String executionScope) {
    return PROVIDER_IDENTITY_PREFIX + stableNodeIdentity + "~" + bootGeneration + "~"
        + executionScope;
  }

  private static String[] providerIdentityFields(String providerIdentity) {
    if (providerIdentity == null || !providerIdentity.startsWith(PROVIDER_IDENTITY_PREFIX)) {
      return null;
    }
    String[] fields = providerIdentity.substring(PROVIDER_IDENTITY_PREFIX.length())
        .split("~", -1);
    if (fields.length != 3
        || fields[0].isEmpty() || fields[1].isEmpty() || fields[2].isEmpty()) {
      return null;
    }
    return fields;
  }

  private static String[] handleFields(String providerHandle) {
    if (providerHandle == null || !providerHandle.startsWith(LOCAL_HANDLE_PREFIX)) {
      return null;
    }
    String[] fields = providerHandle.substring(LOCAL_HANDLE_PREFIX.length()).split(":", -1);
    if (fields.length != 5
        || fields[0].isEmpty() || fields[1].isEmpty() || fields[2].isEmpty()) {
      return null;
    }
    try {
      Long.parseLong(fields[3]);
      Long.parseLong(fields[4]);
      return fields;
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String readIdentity(Path path) throws IOException {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      return "";
    }
    return Files.readString(path, StandardCharsets.UTF_8).trim();
  }

  private static String digest(String... values) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String value : values) {
        digest.update(value.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) 0);
      }
      return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required", e);
    }
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    if (expected == null || actual == null) {
      return expected == actual;
    }
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }

  private static String join(String... fields) {
    StringBuilder result = new StringBuilder();
    for (String field : fields) {
      if (result.length() > 0) {
        result.append('\t');
      }
      result.append(Base64.getUrlEncoder().withoutPadding().encodeToString(
          field.getBytes(StandardCharsets.UTF_8)));
    }
    return result.append('\n').toString();
  }

  private static String[] readFields(Path path, String expectedVersion, int count)
      throws IOException {
    try {
      if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("Terminal process record is not a regular file");
      }
      String[] encoded = Files.readString(path, StandardCharsets.UTF_8).trim().split("\\t", -1);
      if (encoded.length != count) {
        throw new IOException("Malformed terminal process record");
      }
      String[] fields = new String[count];
      for (int i = 0; i < count; i++) {
        fields[i] = new String(
            Base64.getUrlDecoder().decode(encoded[i]), StandardCharsets.UTF_8);
      }
      if (!expectedVersion.equals(fields[0])) {
        throw new IOException("Unsupported terminal process record version");
      }
      return fields;
    } catch (IOException | RuntimeException e) {
      throw sanitized("Unable to read terminal process bootstrap state");
    }
  }

  private static LaunchTransaction readTransaction(
      Path path, String expectedProcessIdentity, String expectedLaunchNonce) throws IOException {
    String[] fields = readFields(path, LAUNCH_TRANSACTION_VERSION, 4);
    TransactionState state;
    try {
      state = TransactionState.valueOf(fields[1]);
    } catch (IllegalArgumentException e) {
      throw new IOException("Malformed terminal launch transaction");
    }
    if (!constantTimeEquals(expectedProcessIdentity, fields[2])
        || !constantTimeEquals(expectedLaunchNonce, fields[3])) {
      throw new IOException("Terminal launch transaction belongs to another process generation");
    }
    return new LaunchTransaction(state);
  }

  private static void writeTransaction(
      Path path, TransactionState state, String processIdentity, String launchNonce)
      throws IOException {
    writeDurably(path, join(
        LAUNCH_TRANSACTION_VERSION, state.name(), processIdentity, launchNonce));
  }

  private static void writeDurably(Path target, String content) throws IOException {
    Path temporary = null;
    try {
      Path parent = target.toAbsolutePath().getParent();
      if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("Terminal bootstrap directory is unavailable");
      }
      temporary = parent.resolve("." + target.getFileName() + "." + UUID.randomUUID());
      try (FileChannel channel = FileChannel.open(
          temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
        ByteBuffer bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
        while (bytes.hasRemaining()) {
          channel.write(bytes);
        }
        channel.force(true);
      }
      try {
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        Files.deleteIfExists(temporary);
        throw new IOException("Terminal bootstrap requires atomic file replacement");
      }
      try (FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
        directory.force(true);
      }
    } catch (IOException | RuntimeException e) {
      if (temporary != null) {
        try {
          Files.deleteIfExists(temporary);
        } catch (IOException ignored) {
          // Preserve the path-free primary failure.
        }
      }
      throw sanitized("Unable to persist terminal process bootstrap state");
    }
  }

  private static IOException sanitized(String message) {
    return new IOException(message);
  }

  private static boolean isEmpty(String value) {
    return value == null || value.isEmpty();
  }

  public static final class LaunchMetadata {
    private final String processIdentity;
    private final String launchNonce;

    LaunchMetadata(String processIdentity, String launchNonce) {
      this.processIdentity = processIdentity;
      this.launchNonce = launchNonce;
    }
  }

  public static final class LaunchReceipt {
    private final String processIdentity;
    private final String launchNonce;
    private final String providerHandle;

    LaunchReceipt(String processIdentity, String launchNonce, String providerHandle) {
      this.processIdentity = processIdentity;
      this.launchNonce = launchNonce;
      this.providerHandle = providerHandle;
    }

    public String getProviderHandle() {
      return providerHandle;
    }

    private String serialize() {
      return join(LAUNCH_RECEIPT_VERSION, processIdentity, launchNonce, providerHandle);
    }
  }

  public static final class LaunchRecovery {
    private final boolean spawned;
    private final String providerHandle;

    private LaunchRecovery(boolean spawned, String providerHandle) {
      this.spawned = spawned;
      this.providerHandle = providerHandle;
    }

    static LaunchRecovery notStarted() {
      return new LaunchRecovery(false, null);
    }

    static LaunchRecovery spawned(String providerHandle) {
      return new LaunchRecovery(true, providerHandle);
    }

    public boolean wasSpawned() {
      return spawned;
    }

    public String getProviderHandle() {
      return providerHandle;
    }
  }

  private enum TransactionState {
    ACTIVE,
    CONSUMED,
    REVOKED
  }

  private static final class LaunchTransaction {
    private final TransactionState state;

    private LaunchTransaction(TransactionState state) {
      this.state = state;
    }
  }
}
