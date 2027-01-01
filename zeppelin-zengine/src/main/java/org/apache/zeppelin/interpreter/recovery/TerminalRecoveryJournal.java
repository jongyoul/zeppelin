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

import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;

import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterSettingManager;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess.TerminalTerminationResult;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterRunningProcess;
import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap;
import org.apache.zeppelin.interpreter.remote.TerminalProcessBootstrap.LaunchRecovery;
import org.apache.zeppelin.util.FileUtils;

/** Crash-safe, per-interpreter-group supervision records for terminal-capable processes. */
final class TerminalRecoveryJournal {
  private static final String VERSION = "terminal-supervision-v4";
  private static final String RECORD_SUFFIX = ".terminal";
  private static final String CONTROLLER_OWNER = "controller.owner";
  private static final String CONTROLLER_GUARD = "controller.guard";
  private static final long STOP_TIMEOUT_MILLIS = 10_000;

  private final ZeppelinConfiguration zConf;
  private final InterpreterSettingManager interpreterSettingManager;
  private final Path directory;
  private final String providerIdentity;
  private final String controllerHandle;

  TerminalRecoveryJournal(
      ZeppelinConfiguration zConf, InterpreterSettingManager interpreterSettingManager)
      throws IOException {
    this(zConf, interpreterSettingManager,
        productionDirectory(zConf),
        RecoveredProcessSupervisor.currentProviderIdentity(),
        RecoveredProcessSupervisor.createLocalHandle(ProcessHandle.current()), true);
  }

  private static Path productionDirectory(ZeppelinConfiguration zConf) throws IOException {
    String recoveryDirectory = zConf.getRecoveryDir();
    if (recoveryDirectory == null || recoveryDirectory.contains("://")) {
      throw new IOException(
          "Terminal supervision requires a node-local filesystem recovery directory");
    }
    return new File(recoveryDirectory, "terminal-supervision").toPath();
  }

  static boolean hasExistingState(ZeppelinConfiguration zConf) throws IOException {
    String recoveryDirectory = zConf.getRecoveryDir();
    if (recoveryDirectory == null || recoveryDirectory.contains("://")) {
      return false;
    }
    Path directory = new File(recoveryDirectory, "terminal-supervision").toPath();
    if (!Files.isDirectory(directory)) {
      return false;
    }
    try (DirectoryStream<Path> records = Files.newDirectoryStream(
        directory, "terminal-*" + RECORD_SUFFIX)) {
      return records.iterator().hasNext();
    }
  }

  TerminalRecoveryJournal(
      ZeppelinConfiguration zConf, InterpreterSettingManager interpreterSettingManager,
      Path directory, String providerIdentity, String controllerHandle,
      boolean requireProductionFileSystem) throws IOException {
    this.zConf = zConf;
    this.interpreterSettingManager = interpreterSettingManager;
    this.providerIdentity = providerIdentity;
    this.controllerHandle = controllerHandle;
    if (providerIdentity == null || controllerHandle == null
        || TerminalProcessBootstrap.stableNodeIdentity(providerIdentity) == null
        || !providerIdentity.equals(
            RecoveredProcessSupervisor.providerIdentityFromHandle(controllerHandle))) {
      throw new IOException(
          "Terminal supervision requires an exact node, boot, scope, and process identity");
    }
    this.directory = directory;
    Files.createDirectories(directory);
    if (requireProductionFileSystem) {
      requireLocalAtomicFileSystem(directory);
    }
    claimControllerNamespace();
  }

  synchronized void recoverAll() throws IOException {
    try (DirectoryStream<Path> records = Files.newDirectoryStream(
        directory, "*" + RECORD_SUFFIX)) {
      for (Path record : records) {
        recover(read(record));
      }
    }
  }

  synchronized void recordLaunchIntent(RemoteInterpreterProcess process) throws IOException {
    if (StringUtils.isEmpty(process.getRecoveryLaunchNonce())
        || StringUtils.isEmpty(process.getRecoveryProcessHandleSource())
        || StringUtils.isEmpty(process.getRecoveryLaunchTransactionSource())
        || StringUtils.isEmpty(process.getRecoveryLaunchTransactionLockSource())
        || StringUtils.isEmpty(process.getRecoveryShutdownReceiptSource())) {
      throw new IOException("Terminal launch is missing exact durable bootstrap receipts");
    }
    Path recordPath = recordPath(
        process.getInterpreterSettingName(), process.getInterpreterGroupId());
    if (Files.isRegularFile(recordPath)) {
      Record existing = readRequired(recordPath);
      if (existing.state != State.STOPPED
          && existing.processIdentity.equals(process.getProcessIdentity())) {
        return;
      }
      if (existing.state != State.STOPPED) {
        throw new IOException(
            "An unresolved terminal process already owns interpreter group "
                + process.getInterpreterGroupId());
      }
    }
    Record intent = Record.launching(
        providerIdentity, process.getInterpreterSettingName(), process.getInterpreterGroupId(),
        process.getProcessIdentity(), process.getRecoveryLaunchNonce(),
        process.getRecoveryProcessHandleSource(),
        process.getRecoveryLaunchTransactionSource(),
        process.getRecoveryLaunchTransactionLockSource(),
        process.getRecoveryShutdownReceiptSource());
    FileUtils.atomicDurableWriteToFile(intent.serialize(), recordPath.toFile());
  }

  synchronized void recordRegistration(RemoteInterpreterProcess process) throws IOException {
    Record existing = exactRecord(process);
    String providerHandle = process.getRecoveryProcessHandle();
    LaunchRecovery launch = recoverLaunchTransaction(existing);
    String receiptedProviderHandle = launch.wasSpawned() ? launch.getProviderHandle() : null;
    if (StringUtils.isEmpty(providerHandle)
        || !MessageDigest.isEqual(
            providerHandle.getBytes(StandardCharsets.UTF_8),
            receiptedProviderHandle == null ? new byte[0]
                : receiptedProviderHandle.getBytes(StandardCharsets.UTF_8))
        || process.getHost() == null || process.getPort() <= 0
        || !providerIdentity.equals(
            RecoveredProcessSupervisor.providerIdentityFromHandle(providerHandle))) {
      throw new IOException("Terminal registration has no exact local provider identity");
    }
    write(existing.registered(process.getHost(), process.getPort(), providerHandle));
  }

  synchronized void recordCapability(RemoteInterpreterProcess process) throws IOException {
    Record existing = exactRecord(process);
    if (existing.state != State.PENDING && existing.state != State.CAPABLE) {
      throw new IOException("Terminal capability cannot be committed from " + existing.state);
    }
    write(existing.capable(process.getVerifiedTerminalProtocolIdentity()));
  }

  synchronized void recordShutdownAcknowledged(RemoteInterpreterProcess process)
      throws IOException {
    Record existing = exactRecord(process);
    write(existing.stopping(
        StringUtils.isNotEmpty(process.getVerifiedTerminalProtocolIdentity())));
  }

  synchronized void recordStopped(RemoteInterpreterProcess process) throws IOException {
    Record existing = exactRecord(process);
    tombstone(existing.withListenerClosedProof());
  }

  synchronized void importLegacyAndRecover(
      String interpreterSettingName, String recoveryData) throws IOException {
    if (StringUtils.isBlank(recoveryData)) {
      return;
    }
    for (String line : recoveryData.split("\\R")) {
      if (StringUtils.isBlank(line)) {
        continue;
      }
      Record record = Record.fromLegacy(interpreterSettingName, line);
      Path recordPath = recordPath(record.interpreterSettingName, record.interpreterGroupId);
      if (Files.isRegularFile(recordPath) && read(recordPath).state == State.STOPPED) {
        // A prior crash-safe migration already proved the legacy process dead. Do not resurrect
        // the stale setting-wide snapshot if its best-effort tombstone was not persisted.
        continue;
      }
      if (!Files.isRegularFile(recordPath)) {
        FileUtils.atomicDurableWriteToFile(record.serialize(), recordPath.toFile());
      }
      recover(readRequired(recordPath));
    }
  }

  private void recover(Record record) throws IOException {
    if (record.state == State.STOPPED) {
      deleteProviderHandleSource(record.providerHandleSource);
      deleteProviderHandleSource(record.shutdownReceiptSource);
      deleteBootstrapDirectory(record.providerHandleSource);
      FileUtils.fsyncDirectory(directory);
      return;
    }
    if (!providerIdentity.equals(record.providerIdentity)) {
      if (TerminalProcessBootstrap.isSameStableNodeAfterReboot(
          record.providerIdentity, providerIdentity)) {
        // A same-node boot transition proves that no PID, PTY, endpoint, or controller from the
        // old boot can still exist. Never inspect a possibly reused PID in the new generation.
        tombstone(record);
        return;
      }
      throw new IOException(
          "Terminal recovery record belongs to another node or execution scope; operator "
              + "verification is required before replacement: " + record.interpreterGroupId);
    }
    if (record.state == State.LAUNCHING) {
      abortPreRegistrationLaunch(record);
      return;
    }
    if (StringUtils.isEmpty(record.providerHandle)) {
      throw new IOException(
          "Unresolved terminal launch intent has no provider-verifiable process handle: "
              + record.interpreterGroupId);
    }

    // A removed interpreter setting must not hide a live process. Recovery is driven entirely by
    // the exact durable record, with the global pool default used only for the temporary client.
    int connectionPoolSize = ZEPPELIN_INTERPRETER_CONNECTION_POOL_SIZE.getIntValue();
    int connectTimeout = (int) zConf.getTime(
        ZeppelinConfiguration.ConfVars.ZEPPELIN_INTERPRETER_CONNECT_TIMEOUT);
    RemoteInterpreterRunningProcess process = new RemoteInterpreterRunningProcess(
        record.interpreterSettingName, record.interpreterGroupId,
        connectTimeout, connectionPoolSize,
        interpreterSettingManager.getInterpreterEventServer().getHost(),
        interpreterSettingManager.getInterpreterEventServer().getPort(),
        record.host, record.port, true);
    process.setRecoveryProcessHandle(record.providerHandle);
    process.setRecoveryReceiptIdentity(
        record.processIdentity, record.launchNonce, record.shutdownReceiptSource);
    if (StringUtils.isNotEmpty(record.protocolIdentity)
        && record.protocolIdentity.startsWith(
            org.apache.zeppelin.user.AuthenticationInfo.TERMINAL_PROTOCOL_VERSION + ":")) {
      process.markTerminalProtocolVerified(record.protocolIdentity);
    }
    boolean durableShutdownReceipt = process.hasValidTerminalShutdownReceipt();
    if (durableShutdownReceipt && record.state != State.STOPPING) {
      markStopping(record);
      record = readRequired(recordPath(
          record.interpreterSettingName, record.interpreterGroupId));
    }
    boolean shutdownAlreadyJournaled = durableShutdownReceipt
        || (record.state == State.STOPPING && record.shutdownAcknowledged);
    Record recoveryRecord = record;
    TerminalTerminationResult result = process.terminateTerminalProcess(
        shutdownAlreadyJournaled, durableShutdownReceipt || record.listenerClosed,
        () -> markStopping(recoveryRecord), STOP_TIMEOUT_MILLIS);
    if (!result.isConfirmed()) {
      throw new IOException(
          "Terminal recovery could not prove either clean shutdown or exact provider and "
              + "endpoint death for " + record.interpreterGroupId);
    }
    tombstone(readRequired(recordPath(
        record.interpreterSettingName, record.interpreterGroupId)).withListenerClosedProof());
  }

  private void abortPreRegistrationLaunch(Record record) throws IOException {
    LaunchRecovery launch = recoverLaunchTransaction(record);
    if (!launch.wasSpawned()) {
      // ACTIVE was atomically revoked under the same lock used by the launcher helper. A delayed
      // helper cannot subsequently exec the interpreter, so the intent is definitely unspawned.
      tombstone(record);
      return;
    }
    String providerHandle = launch.getProviderHandle();
    if (!RecoveredProcessSupervisor.terminate(providerHandle, STOP_TIMEOUT_MILLIS)
        || !RecoveredProcessSupervisor.isExactProcessTerminated(providerHandle)) {
      throw new IOException(
          "Unable to prove provider termination for unregistered terminal launch "
              + record.interpreterGroupId);
    }
    // Before registration there is no accepted endpoint and therefore no listener/RPC
    // acknowledgment to trust. Exact provider death proves that the unregistered listener cannot
    // survive; only then may the intent be tombstoned.
    tombstone(record.withProviderHandle(providerHandle));
  }

  private LaunchRecovery recoverLaunchTransaction(Record record) throws IOException {
    if (StringUtils.isEmpty(record.providerHandleSource)
        || StringUtils.isEmpty(record.launchTransactionSource)
        || StringUtils.isEmpty(record.launchTransactionLockSource)
        || StringUtils.isEmpty(record.launchNonce)) {
      throw new IOException(
          "Unresolved terminal launch intent has no durable launch transaction for "
              + record.interpreterGroupId);
    }
    try {
      return TerminalProcessBootstrap.recoverLaunchTransaction(
          Path.of(record.launchTransactionSource),
          Path.of(record.launchTransactionLockSource),
          Path.of(record.providerHandleSource),
          record.processIdentity, record.launchNonce);
    } catch (IOException | RuntimeException e) {
      throw new IOException("Unable to recover protected terminal launch state");
    }
  }

  private synchronized void markStopping(Record expected) throws IOException {
    Path path = recordPath(expected.interpreterSettingName, expected.interpreterGroupId);
    Record current = readRequired(path);
    if (!current.processIdentity.equals(expected.processIdentity)) {
      throw new IOException("Terminal shutdown acknowledgment belongs to a stale process");
    }
    write(current.stopping(StringUtils.isNotEmpty(current.protocolIdentity)));
  }

  private Record exactRecord(RemoteInterpreterProcess process) throws IOException {
    Path path = recordPath(process.getInterpreterSettingName(), process.getInterpreterGroupId());
    Record existing = readRequired(path);
    if (!existing.processIdentity.equals(process.getProcessIdentity())) {
      throw new IOException("Terminal process does not own its durable supervision record");
    }
    return existing;
  }

  private void write(Record record) throws IOException {
    FileUtils.atomicDurableWriteToFile(
        record.serialize(), recordPath(
            record.interpreterSettingName, record.interpreterGroupId).toFile());
  }

  private void tombstone(Record record) throws IOException {
    Record stopped = record.stopped();
    write(stopped);
    deleteProviderHandleSource(record.providerHandleSource);
    deleteProviderHandleSource(record.shutdownReceiptSource);
    deleteBootstrapDirectory(record.providerHandleSource);
    FileUtils.fsyncDirectory(directory);
  }

  private void deleteProviderHandleSource(String source) throws IOException {
    if (StringUtils.isNotEmpty(source)) {
      Files.deleteIfExists(Path.of(source));
    }
  }

  private void deleteBootstrapDirectory(String launchReceiptSource) throws IOException {
    if (StringUtils.isEmpty(launchReceiptSource)) {
      return;
    }
    Path receipt = Path.of(launchReceiptSource);
    if (!"launch.receipt".equals(receipt.getFileName().toString())) {
      return;
    }
    Path parent = receipt.getParent();
    if (parent == null || !parent.getFileName().toString().startsWith(
        "zeppelin-interpreter-bootstrap-")) {
      return;
    }
    Files.deleteIfExists(parent.resolve("registration.key"));
    Files.deleteIfExists(parent.resolve("launch.metadata"));
    Files.deleteIfExists(parent.resolve("launch.transaction"));
    Files.deleteIfExists(parent.resolve("launch.transaction.lock"));
    Files.deleteIfExists(parent.resolve("shutdown.receipt"));
    Files.deleteIfExists(parent);
  }

  private void claimControllerNamespace() throws IOException {
    Path guard = directory.resolve(CONTROLLER_GUARD);
    try (FileChannel channel = FileChannel.open(
        guard, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         FileLock ignored = tryLock(channel)) {
      Path owner = directory.resolve(CONTROLLER_OWNER);
      if (Files.isRegularFile(owner)) {
        String previous = new String(
            Files.readAllBytes(owner), StandardCharsets.US_ASCII).trim();
        if (!controllerHandle.equals(previous)
            && !RecoveredProcessSupervisor.isExactProcessTerminated(previous, providerIdentity)) {
          throw new IOException(
              "Terminal supervision directory is owned by another live or unverifiable controller");
        }
      }
      FileUtils.atomicDurableWriteToFile(controllerHandle + "\n", owner.toFile());
    }
  }

  private FileLock tryLock(FileChannel channel) throws IOException {
    try {
      FileLock lock = channel.tryLock();
      if (lock == null) {
        throw new IOException("Terminal supervision controller lock is already held");
      }
      return lock;
    } catch (OverlappingFileLockException e) {
      throw new IOException("Terminal supervision controller lock is already held", e);
    }
  }

  private void requireLocalAtomicFileSystem(Path path) throws IOException {
    FileStore store = Files.getFileStore(path);
    String type = store.type().toLowerCase(Locale.ROOT);
    if (!(type.equals("ext4") || type.equals("xfs") || type.equals("btrfs")
        || type.equals("tmpfs") || type.equals("overlay") || type.equals("zfs"))) {
      throw new IOException(
          "Unsupported terminal supervision filesystem " + store.type()
              + "; use a node-local atomic Linux filesystem");
    }
  }

  private Path recordPath(String settingName, String groupId) {
    return directory.resolve("terminal-" + digest(settingName, groupId) + RECORD_SUFFIX);
  }

  private Record readRequired(Path path) throws IOException {
    if (!Files.isRegularFile(path)) {
      throw new IOException("Missing terminal supervision record");
    }
    return read(path);
  }

  private Record read(Path path) throws IOException {
    return Record.parse(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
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

  private enum State {
    LAUNCHING,
    PENDING,
    CAPABLE,
    STOPPING,
    STOPPED
  }

  private static final class Record {
    private final State state;
    private final String providerIdentity;
    private final String interpreterSettingName;
    private final String interpreterGroupId;
    private final String processIdentity;
    private final String launchNonce;
    private final String providerHandleSource;
    private final String launchTransactionSource;
    private final String launchTransactionLockSource;
    private final String shutdownReceiptSource;
    private final String host;
    private final int port;
    private final String providerHandle;
    private final String protocolIdentity;
    private final boolean shutdownAcknowledged;
    private final boolean listenerClosed;

    private Record(
        State state, String providerIdentity, String interpreterSettingName,
        String interpreterGroupId, String processIdentity, String host, int port,
        String launchNonce, String providerHandleSource, String launchTransactionSource,
        String launchTransactionLockSource, String shutdownReceiptSource,
        String providerHandle, String protocolIdentity, boolean shutdownAcknowledged,
        boolean listenerClosed) {
      this.state = state;
      this.providerIdentity = providerIdentity;
      this.interpreterSettingName = interpreterSettingName;
      this.interpreterGroupId = interpreterGroupId;
      this.processIdentity = processIdentity;
      this.launchNonce = launchNonce;
      this.providerHandleSource = providerHandleSource;
      this.launchTransactionSource = launchTransactionSource;
      this.launchTransactionLockSource = launchTransactionLockSource;
      this.shutdownReceiptSource = shutdownReceiptSource;
      this.host = host;
      this.port = port;
      this.providerHandle = providerHandle;
      this.protocolIdentity = protocolIdentity;
      this.shutdownAcknowledged = shutdownAcknowledged;
      this.listenerClosed = listenerClosed;
    }

    static Record launching(
        String providerIdentity, String settingName, String groupId, String processIdentity,
        String launchNonce, String providerHandleSource, String launchTransactionSource,
        String launchTransactionLockSource, String shutdownReceiptSource) {
      return new Record(
          State.LAUNCHING, providerIdentity, settingName, groupId, processIdentity,
          null, -1, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          null, null, false, false);
    }

    static Record fromLegacy(String settingName, String line) throws IOException {
      String[] fields = line.split("\\t", -1);
      if (fields.length < 2) {
        throw new IOException("Malformed legacy terminal recovery record");
      }
      String[] endpoint = fields[1].split(":", -1);
      String processIdentity = "legacy-" + digest(settingName, line);
      if (endpoint.length != 2) {
        return launching(
            null, settingName, fields[0], processIdentity, null, null, null, null, null);
      }
      String providerHandle = fields.length == 5 ? fields[4] : null;
      String providerIdentity =
          RecoveredProcessSupervisor.providerIdentityFromHandle(providerHandle);
      if (providerIdentity == null) {
        return launching(
            null, settingName, fields[0], processIdentity, null, null, null, null, null);
      }
      if (fields.length != 5) {
        return launching(
            null, settingName, fields[0], processIdentity, null, null, null, null, null);
      }
      State state = fields[3].startsWith("terminal-auth-v2:")
          ? State.CAPABLE : State.PENDING;
      try {
        return new Record(
            state, providerIdentity, settingName, fields[0], processIdentity,
            endpoint[0], Integer.parseInt(endpoint[1]), null, null, null, null, null,
            providerHandle,
            fields[3], false, false);
      } catch (NumberFormatException e) {
        throw new IOException("Malformed legacy terminal recovery endpoint", e);
      }
    }

    Record registered(String host, int port, String providerHandle) {
      return new Record(
          State.PENDING, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle, null, false, false);
    }

    Record capable(String protocolIdentity) throws IOException {
      if (StringUtils.isEmpty(protocolIdentity)) {
        throw new IOException("Terminal protocol identity is missing");
      }
      return new Record(
          State.CAPABLE, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle,
          protocolIdentity, false, false);
    }

    Record stopping(boolean listenerClosed) {
      return new Record(
          State.STOPPING, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle,
          protocolIdentity, true, listenerClosed);
    }

    Record stopped() {
      return new Record(
          State.STOPPED, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle,
          protocolIdentity, shutdownAcknowledged, listenerClosed);
    }

    Record withProviderHandle(String providerHandle) {
      return new Record(
          state, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle,
          protocolIdentity, shutdownAcknowledged, listenerClosed);
    }

    Record withListenerClosedProof() {
      return new Record(
          state, providerIdentity, interpreterSettingName, interpreterGroupId,
          processIdentity, host, port, launchNonce, providerHandleSource,
          launchTransactionSource, launchTransactionLockSource, shutdownReceiptSource,
          providerHandle,
          protocolIdentity, shutdownAcknowledged, true);
    }

    String serialize() {
      return String.join("\t",
          VERSION, state.name(), encode(providerIdentity), encode(interpreterSettingName),
          encode(interpreterGroupId), encode(processIdentity), encode(host),
          Integer.toString(port), encode(launchNonce), encode(providerHandleSource),
          encode(launchTransactionSource), encode(launchTransactionLockSource),
          encode(shutdownReceiptSource), encode(providerHandle), encode(protocolIdentity),
          Boolean.toString(shutdownAcknowledged), Boolean.toString(listenerClosed)) + "\n";
    }

    static Record parse(String serialized) throws IOException {
      String[] fields = serialized.trim().split("\\t", -1);
      if (fields.length != 17 || !VERSION.equals(fields[0])) {
        throw new IOException("Unsupported terminal supervision record");
      }
      try {
        return new Record(
            State.valueOf(fields[1]), decode(fields[2]), decode(fields[3]), decode(fields[4]),
            decode(fields[5]), decode(fields[6]), Integer.parseInt(fields[7]),
            decode(fields[8]), decode(fields[9]), decode(fields[10]), decode(fields[11]),
            decode(fields[12]), decode(fields[13]), decode(fields[14]),
            Boolean.parseBoolean(fields[15]), Boolean.parseBoolean(fields[16]));
      } catch (IllegalArgumentException e) {
        throw new IOException("Malformed terminal supervision record", e);
      }
    }

    private static String encode(String value) {
      if (value == null) {
        return "";
      }
      return Base64.getUrlEncoder().withoutPadding().encodeToString(
          value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
      return value.isEmpty() ? null : new String(
          Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }
  }
}
