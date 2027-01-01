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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.ExecuteException;
import org.apache.hadoop.yarn.util.ConverterUtils;
import org.apache.zeppelin.interpreter.YarnAppMonitor;
import org.apache.zeppelin.interpreter.util.ProcessLauncher;
import org.apache.zeppelin.user.SessionProof;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

public class ExecRemoteInterpreterProcess extends RemoteInterpreterManagedProcess {

  private static final Logger LOGGER = LoggerFactory.getLogger(ExecRemoteInterpreterProcess.class);

  private static final Pattern YARN_APP_PATTER = Pattern.compile("Submitted application (\\w+)");

  private final String interpreterRunner;
  private InterpreterProcessLauncher interpreterProcessLauncher;
  private Path bootstrapDirectory;
  private Path registrationKeyFile;
  private Path launchMetadataFile;
  private Path launchReceiptFile;
  private Path launchTransactionFile;
  private Path launchTransactionLockFile;
  private Path shutdownReceiptFile;
  private String launchNonce;
  private volatile String recoveryProcessHandle;

  public ExecRemoteInterpreterProcess(
      int intpEventServerPort,
      String intpEventServerHost,
      String interpreterPortRange,
      String intpDir,
      String localRepoDir,
      Map<String, String> env,
      int connectTimeout,
      int connectionPoolSize,
      String interpreterSettingName,
      String interpreterGroupId,
      boolean isUserImpersonated,
      String intpRunner) {
    super(intpEventServerPort, intpEventServerHost, interpreterPortRange, intpDir, localRepoDir, env, connectTimeout,
        connectionPoolSize, interpreterSettingName, interpreterGroupId, isUserImpersonated);
    this.interpreterRunner = intpRunner;
  }

  @Override
  public synchronized boolean prepareAuthenticatedRegistration() throws IOException {
    if (isUserImpersonated()) {
      // A 0600 bootstrap file owned by the server user cannot safely be handed through the
      // configured impersonation command. Do not weaken its permissions or expose its contents.
      return false;
    }
    String registrationKey = SessionProof.generateKey();
    bootstrapDirectory = createOwnerOnlyTempDirectory();
    registrationKeyFile = createOwnerOnlyFile(bootstrapDirectory.resolve("registration.key"));
    Files.write(registrationKeyFile, registrationKey.getBytes(StandardCharsets.UTF_8));
    launchMetadataFile = bootstrapDirectory.resolve("launch.metadata");
    launchReceiptFile = bootstrapDirectory.resolve("launch.receipt");
    launchTransactionFile = bootstrapDirectory.resolve("launch.transaction");
    launchTransactionLockFile = createOwnerOnlyFile(
        bootstrapDirectory.resolve("launch.transaction.lock"));
    shutdownReceiptFile = bootstrapDirectory.resolve("shutdown.receipt");
    launchNonce = UUID.randomUUID().toString();
    TerminalProcessBootstrap.writeLaunchMetadata(
        launchMetadataFile, getProcessIdentity(), launchNonce);
    TerminalProcessBootstrap.prepareLaunchTransaction(
        launchTransactionFile, launchTransactionLockFile, getProcessIdentity(), launchNonce);
    getEnv().put(TerminalProcessBootstrap.REGISTRATION_KEY_FILE_ENV,
        registrationKeyFile.toAbsolutePath().toString());
    getEnv().put(TerminalProcessBootstrap.LAUNCH_METADATA_FILE_ENV,
        launchMetadataFile.toAbsolutePath().toString());
    getEnv().put(TerminalProcessBootstrap.LAUNCH_RECEIPT_FILE_ENV,
        launchReceiptFile.toAbsolutePath().toString());
    getEnv().put(TerminalProcessBootstrap.LAUNCH_TRANSACTION_FILE_ENV,
        launchTransactionFile.toAbsolutePath().toString());
    getEnv().put(TerminalProcessBootstrap.LAUNCH_TRANSACTION_LOCK_FILE_ENV,
        launchTransactionLockFile.toAbsolutePath().toString());
    getEnv().put(TerminalProcessBootstrap.SHUTDOWN_RECEIPT_FILE_ENV,
        shutdownReceiptFile.toAbsolutePath().toString());
    setRegistrationKey(registrationKey);
    return true;
  }

  private Path createOwnerOnlyTempDirectory() throws IOException {
    try {
      return Files.createTempDirectory(
          "zeppelin-interpreter-bootstrap-",
          PosixFilePermissions.asFileAttribute(
              PosixFilePermissions.fromString("rwx------")));
    } catch (UnsupportedOperationException e) {
      Path path = Files.createTempDirectory("zeppelin-interpreter-bootstrap-");
      if (!path.toFile().setReadable(false, false)
          || !path.toFile().setWritable(false, false)
          || !path.toFile().setExecutable(false, false)
          || !path.toFile().setReadable(true, true)
          || !path.toFile().setWritable(true, true)
          || !path.toFile().setExecutable(true, true)) {
        Files.deleteIfExists(path);
        throw new IOException("Unable to protect interpreter bootstrap directory");
      }
      return path;
    }
  }

  private Path createOwnerOnlyFile(Path path) throws IOException {
    try {
      return Files.createFile(path, PosixFilePermissions.asFileAttribute(
          PosixFilePermissions.fromString("rw-------")));
    } catch (UnsupportedOperationException e) {
      Files.createFile(path);
      if (!path.toFile().setReadable(false, false)
          || !path.toFile().setWritable(false, false)
          || !path.toFile().setReadable(true, true)
          || !path.toFile().setWritable(true, true)) {
        Files.deleteIfExists(path);
        throw new IOException("Unable to protect interpreter registration bootstrap file");
      }
      return path;
    }
  }

  @Override
  public void start(String userName) throws IOException {
    // start server process
    CommandLine cmdLine = CommandLine.parse(interpreterRunner);
    cmdLine.addArgument("-d", false);
    cmdLine.addArgument(getInterpreterDir(), false);
    cmdLine.addArgument("-c", false);
    cmdLine.addArgument(getIntpEventServerHost(), false);
    cmdLine.addArgument("-p", false);
    cmdLine.addArgument(String.valueOf(intpEventServerPort), false);
    cmdLine.addArgument("-r", false);
    cmdLine.addArgument(getInterpreterPortRange(), false);
    cmdLine.addArgument("-i", false);
    cmdLine.addArgument(getInterpreterGroupId(), false);
    if (isUserImpersonated() && !userName.equals("anonymous")) {
      cmdLine.addArgument("-u", false);
      cmdLine.addArgument(userName, false);
    }
    cmdLine.addArgument("-l", false);
    cmdLine.addArgument(getLocalRepoDir(), false);
    cmdLine.addArgument("-g", false);
    cmdLine.addArgument(getInterpreterSettingName(), false);
    interpreterProcessLauncher = new InterpreterProcessLauncher(cmdLine, getEnv());
    interpreterProcessLauncher.launch();
    interpreterProcessLauncher.waitForReady(getConnectTimeout());
    if (interpreterProcessLauncher.isLaunchTimeout()) {
      throw new IOException(
          String.format("Interpreter Process creation is time out in %d seconds", getConnectTimeout() / 1000) + "\n"
              + "You can increase timeout threshold via "
              + "setting zeppelin.interpreter.connect.timeout of this interpreter.\n"
              + interpreterProcessLauncher.getErrorMessage());
    }

    if (!interpreterProcessLauncher.isRunning()) {
      throw new IOException("Fail to launch interpreter process:\n" + interpreterProcessLauncher.getErrorMessage());
    }

    if (isHadoopClientAvailable()) {
      String launchOutput = interpreterProcessLauncher.getProcessLaunchOutput();
      Matcher m = YARN_APP_PATTER.matcher(launchOutput);
      if (m.find()) {
        String appId = m.group(1);
        LOGGER.info("Detected yarn app: {}, add it to YarnAppMonitor", appId);
        YarnAppMonitor.get().addYarnApp(ConverterUtils.toApplicationId(appId), this);
      }
    }
  }

  private boolean isHadoopClientAvailable() {
    try {
      Class.forName("org.apache.hadoop.yarn.conf.YarnConfiguration");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  @Override
  public void processStarted(int port, String host) {
    super.processStarted(port, host);
    captureRecoveryProcessHandle();
    deleteRegistrationKeyFile();
  }

  @Override
  protected void processRegistrationCommitted() {
    // for yarn cluster it may be transitioned from COMPLETED to RUNNING.
    interpreterProcessLauncher.onProcessRunning();
  }

  @Override
  public void stop() {
    deleteRegistrationKeyFile();
    if (isRunning()) {
      super.stop();
      // wait for a clean shutdown
      this.interpreterProcessLauncher.waitForShutdown(RemoteInterpreterServer.DEFAULT_SHUTDOWN_TIMEOUT + 500);
      // kill process
      this.interpreterProcessLauncher.stop();
      this.interpreterProcessLauncher = null;
      LOGGER.info("Remote exec process of interpreter group: {} is terminated", getInterpreterGroupId());
    } else {
      // Shutdown connection
      super.close();
      if (recoveryProcessHandle == null && getHost() == null) {
        deleteBootstrapFiles();
      }
      LOGGER.warn("Try to stop a not running interpreter process of interpreter group: {}", getInterpreterGroupId());
    }
  }

  @Override
  public synchronized String getRecoveryProcessHandle() {
    if (recoveryProcessHandle == null) {
      captureRecoveryProcessHandle();
    }
    return recoveryProcessHandle;
  }

  @Override
  public synchronized String getRecoveryProcessHandleSource() {
    return launchReceiptFile == null ? null : launchReceiptFile.toAbsolutePath().toString();
  }

  @Override
  public synchronized String getRecoveryLaunchTransactionSource() {
    return launchTransactionFile == null
        ? null : launchTransactionFile.toAbsolutePath().toString();
  }

  @Override
  public synchronized String getRecoveryLaunchTransactionLockSource() {
    return launchTransactionLockFile == null
        ? null : launchTransactionLockFile.toAbsolutePath().toString();
  }

  @Override
  public synchronized String getRecoveryLaunchNonce() {
    return launchNonce;
  }

  @Override
  public synchronized String getRecoveryShutdownReceiptSource() {
    return shutdownReceiptFile == null ? null : shutdownReceiptFile.toAbsolutePath().toString();
  }

  @Override
  protected void onTerminalTerminationConfirmed() {
    deleteRegistrationKeyFile();
    deleteBootstrapFiles();
    interpreterProcessLauncher = null;
  }

  private synchronized void captureRecoveryProcessHandle() {
    if (launchReceiptFile == null || launchNonce == null) {
      return;
    }
    try {
      recoveryProcessHandle = TerminalProcessBootstrap.readLaunchReceipt(
          launchReceiptFile, getProcessIdentity(), launchNonce).getProviderHandle();
    } catch (IOException e) {
      LOGGER.warn("Unable to capture exact interpreter provider process identity", e);
    }
  }

  private synchronized void deleteBootstrapFiles() {
    if (bootstrapDirectory == null) {
      return;
    }
    try {
      deleteIfPresent(registrationKeyFile);
      deleteIfPresent(launchMetadataFile);
      deleteIfPresent(launchReceiptFile);
      deleteIfPresent(launchTransactionFile);
      deleteIfPresent(launchTransactionLockFile);
      deleteIfPresent(shutdownReceiptFile);
      Files.deleteIfExists(bootstrapDirectory);
    } catch (IOException e) {
      LOGGER.warn("Unable to remove interpreter bootstrap directory", e);
    } finally {
      registrationKeyFile = null;
      launchMetadataFile = null;
      launchReceiptFile = null;
      launchTransactionFile = null;
      launchTransactionLockFile = null;
      shutdownReceiptFile = null;
      bootstrapDirectory = null;
    }
  }

  private void deleteIfPresent(Path path) throws IOException {
    if (path != null) {
      Files.deleteIfExists(path);
    }
  }

  private synchronized void deleteRegistrationKeyFile() {
    if (registrationKeyFile == null) {
      return;
    }
    try {
      Files.deleteIfExists(registrationKeyFile);
    } catch (IOException e) {
      LOGGER.warn("Unable to remove interpreter registration bootstrap file", e);
    } finally {
      registrationKeyFile = null;
    }
  }

  @VisibleForTesting
  public String getInterpreterRunner() {
    return interpreterRunner;
  }

  @Override
  public boolean isAlive() {
    return interpreterProcessLauncher != null && interpreterProcessLauncher.isAlive();
  }

  @Override
  public boolean isRunning() {
    return interpreterProcessLauncher != null && interpreterProcessLauncher.isRunning();
  }

  @Override
  public String getErrorMessage() {
    return this.interpreterProcessLauncher != null
        ? this.interpreterProcessLauncher.getErrorMessage()
        : "";
  }

  private class InterpreterProcessLauncher extends ProcessLauncher {

    public InterpreterProcessLauncher(CommandLine commandLine, Map<String, String> envs) {
      super(commandLine, envs);
    }

    public void waitForShutdown(int timeout) {
      synchronized (this) {
        long startTime = System.currentTimeMillis();
        long timeoutTime = startTime + timeout;
        while (state == State.RUNNING && !Thread.currentThread().isInterrupted()) {
          long timetoTimeout = timeoutTime - System.currentTimeMillis();
          if (timetoTimeout <= 0) {
            LOGGER.warn("Shutdown timeout reached");
            break;
          }
          try {
            wait(timetoTimeout);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.error("waitForShutdown interrupted", e);
          }
        }
      }
    }

    @Override
    public void waitForReady(int timeout) {
      synchronized (this) {
        long startTime = System.currentTimeMillis();
        long timeoutTime = startTime + timeout;
        // RUNNING means interpreter process notify zeppelin-server (onProcessRunning is called)
        // it is in RUNNING state.
        // TERMINATED means the launcher fail to launch interpreter process.
        while (state != State.RUNNING && state != State.TERMINATED
                && !Thread.currentThread().isInterrupted()) {
          long timetoTimeout = timeoutTime - System.currentTimeMillis();
          if (timetoTimeout <= 0) {
            LOGGER.warn("Ready timeout reached");
            break;
          }
          try {
            wait(timetoTimeout);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("waitForReady interrupted", e);
          }
        }
      }
      this.stopCatchLaunchOutput();
      if (state == State.LAUNCHED) {
        onTimeout();
      }
    }

    @Override
    public void onProcessRunning() {
      super.onProcessRunning();
      synchronized (this) {
        notifyAll();
      }
    }

    @Override
    public void onProcessComplete(int exitValue) {
      LOGGER.warn("Process is exited with exit value {}", exitValue);
      if (isSparkYarnClusterMode()) {
        // don't call notify in yarn-cluster mode
        synchronized (this) {
          notifyAll();
        }
      } else if (isFlinkApplicationMode() && exitValue == 0) {
        // Don't update transition state when flink launcher process exist
        // in flink application mode.
        synchronized (this) {
          notifyAll();
        }
        return;
      }
      // For yarn-cluster mode, client process will exit with exit value 0
      // after submitting spark app. So don't move to TERMINATED state when exitValue
      // is 0.
      if (exitValue != 0) {
        transition(State.TERMINATED);
      } else {
        transition(State.COMPLETED);
      }
    }

    private boolean isSparkYarnClusterMode() {
      return Boolean.parseBoolean(
              getEnv().getOrDefault("ZEPPELIN_SPARK_YARN_CLUSTER", "false"));
    }

    private boolean isFlinkApplicationMode() {
      return getEnv().containsKey("ZEPPELIN_FLINK_APPLICATION_MODE");
    }

    @Override
    public void onProcessFailed(ExecuteException e) {
      super.onProcessFailed(e);
      synchronized (this) {
        notifyAll();
      }
    }
  }
}
