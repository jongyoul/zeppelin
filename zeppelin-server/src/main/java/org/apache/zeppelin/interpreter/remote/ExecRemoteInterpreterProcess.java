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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.ExecuteException;
import org.apache.hadoop.yarn.util.ConverterUtils;
import org.apache.zeppelin.interpreter.YarnAppMonitor;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessLaunchIdentity;
import org.apache.zeppelin.interpreter.launcher.InterpreterProcessRetirementService;
import org.apache.zeppelin.interpreter.util.ProcessLauncher;
import org.apache.zeppelin.util.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

public class ExecRemoteInterpreterProcess extends RemoteInterpreterManagedProcess {

  private static final Logger LOGGER = LoggerFactory.getLogger(ExecRemoteInterpreterProcess.class);

  private static final Pattern YARN_APP_PATTER = Pattern.compile("Submitted application (\\w+)");
  private static final long RETIREMENT_RESERVE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

  private enum LaunchState {
    NEW,
    PREPARED,
    RELEASED,
    RETIREMENT_PENDING,
    TERMINAL
  }

  private final String interpreterRunner;
  private InterpreterProcessLauncher interpreterProcessLauncher;
  private volatile org.apache.hadoop.yarn.api.records.ApplicationId yarnApplicationId;
  private Path launchCredentialDirectory;
  private Path reservedLaunchGate;
  private Path reservedProcessGroupFile;
  private long reservedLaunchDeadlineNanos;
  private long reservedAdmissionDeadlineNanos;
  private InterpreterProcessLaunchIdentity reservedLaunchIdentity;
  private volatile LaunchState launchState = LaunchState.NEW;
  private boolean launcherCleanupPerformed;
  private IOException launchRetirementFailure;
  private boolean windowsCompatibilityLaunch;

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
  public void start(String userName) throws IOException {
    if (isWindows()) {
      startWindowsCompatibility(userName);
      return;
    }
    prepareStart(userName);
    try {
      admitProviderIdentity();
    } catch (IOException | RuntimeException e) {
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        e.addSuppressed(abortFailure);
      }
      throw e;
    }
    releasePreparedStart();
  }

  /**
   * Preserves the documented ordinary Windows launcher without claiming a POSIX process-group
   * reservation or restart-retirement proof. The batch runner still consumes both bootstrap
   * credentials from owner-only ACL-protected files, and registration binds the exact Java PID and
   * birth time to the authenticated endpoint. Explicit reservation and durable retirement features
   * remain unavailable until Windows has an attested supervisor adapter.
   */
  private synchronized void startWindowsCompatibility(String userName) throws IOException {
    if (interpreterProcessLauncher != null) {
      throw new IOException("Interpreter process has already been started");
    }
    windowsCompatibilityLaunch = true;
    reservedLaunchDeadlineNanos = deadlineAfterMillis(getConnectTimeout());
    reservedAdmissionDeadlineNanos = reservedLaunchDeadlineNanos;
    Map<String, String> environment = prepareCredentialEnvironment();
    try {
      launch(userName, environment);
      interpreterProcessLauncher.waitForReadyUntil(reservedAdmissionDeadlineNanos);
      validateReadyProcess();
      String locator = interpreterProcessLauncher.waitForProcessIdentity(
          RemoteInterpreterServer.class.getName(), getInterpreterGroupId(),
          reservedAdmissionDeadlineNanos);
      reservedLaunchIdentity = new InterpreterProcessLaunchIdentity(
          InterpreterProcessLaunchIdentity.LOCAL_PROCESS,
          getInterpreterGroupId(), getIncarnationId(), locator,
          InterpreterProcessLaunchIdentity.localProviderAuthority());
      setProviderAuthority(reservedLaunchIdentity.getProviderAuthority());
      // From this point the retained launcher is the only exact authority for the Windows child.
      // Publish pending before any further validation can fail so the managed group cannot discard
      // a live child that still needs bounded launcher-owned retirement.
      markProviderIdentityRetirementPending();
      if (!isProviderIdentityCurrent(locator)) {
        throw new IOException("Windows interpreter process identity changed during launch");
      }
      detectAndMonitorYarnApplication();
      launchState = LaunchState.RELEASED;
    } catch (IOException | RuntimeException e) {
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        e.addSuppressed(abortFailure);
      }
      throw e;
    } finally {
      cleanupLaunchFiles();
    }
  }

  /**
   * Starts the actual local interpreter incarnation behind a release gate. Bootstrap credentials
   * are supplied only through an owner-only file and are never placed in the child environment.
   */
  public synchronized InterpreterProcessLaunchIdentity prepareStart(String userName)
      throws IOException {
    if (interpreterProcessLauncher != null) {
      throw new IOException("Interpreter process has already been started");
    }
    validateReservedLaunchProvider(userName);
    reservedLaunchDeadlineNanos = deadlineAfterMillis(getConnectTimeout());
    long nowNanos = System.nanoTime();
    long remainingNanos = Math.max(1, reservedLaunchDeadlineNanos - nowNanos);
    long retirementReserveNanos = Math.min(
        RETIREMENT_RESERVE_NANOS, Math.max(1, remainingNanos / 4));
    reservedAdmissionDeadlineNanos = Math.max(
        nowNanos + 1, reservedLaunchDeadlineNanos - retirementReserveNanos);
    Map<String, String> reservedEnvironment = prepareCredentialEnvironment();
    addReservedLaunchGate(reservedEnvironment);
    try {
      launch(userName, reservedEnvironment);
      String locator = interpreterProcessLauncher.waitForLaunchedProcessGroupIdentity(
          reservedAdmissionDeadlineNanos);
      reservedLaunchIdentity = new InterpreterProcessLaunchIdentity(
          InterpreterProcessLaunchIdentity.LOCAL_PROCESS,
          getInterpreterGroupId(), getIncarnationId(), locator,
          InterpreterProcessLaunchIdentity.localProviderAuthority());
      setProviderAuthority(reservedLaunchIdentity.getProviderAuthority());
      markProviderIdentityRetirementPending();
      launchState = LaunchState.PREPARED;
      return reservedLaunchIdentity;
    } catch (IOException | RuntimeException e) {
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        e.addSuppressed(abortFailure);
      }
      throw e;
    }
  }

  /** Releases a prepared process and waits for authenticated registration within the same budget. */
  public synchronized void releasePreparedStart() throws IOException {
    if (reservedLaunchIdentity == null || reservedLaunchGate == null
        || interpreterProcessLauncher == null) {
      throw new IOException("Interpreter process launch was not prepared");
    }
    if (!isPreparedLaunchIdentityCurrent(reservedLaunchIdentity.getLocator())) {
      IOException failure = new IOException(
          "Prepared interpreter process identity changed before release");
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        failure.addSuppressed(abortFailure);
      }
      throw failure;
    }
    if (System.nanoTime() >= reservedAdmissionDeadlineNanos) {
      IOException failure = new IOException(
          "Interpreter launch deadline reached before durable release");
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        failure.addSuppressed(abortFailure);
      }
      throw failure;
    }
    try {
      FileUtils.atomicWriteToFile("release\n", reservedLaunchGate.toFile(),
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      interpreterProcessLauncher.waitForReadyUntil(reservedAdmissionDeadlineNanos);
      validateReadyProcess();
      interpreterProcessLauncher.waitForProcessIdentity(
          RemoteInterpreterServer.class.getName(), getInterpreterGroupId(),
          reservedAdmissionDeadlineNanos);
      if (!isPreparedLaunchIdentityCurrent(reservedLaunchIdentity.getLocator())) {
        throw new IOException(
            "Registered interpreter JVM left the admitted process group");
      }
      detectAndMonitorYarnApplication();
      launchState = LaunchState.RELEASED;
    } catch (IOException | RuntimeException e) {
      try {
        abortPreparedStart();
      } catch (IOException abortFailure) {
        e.addSuppressed(abortFailure);
      }
      throw e;
    } finally {
      cleanupLaunchFiles();
    }
  }

  /** Aborts a prepared launch without creating a new timeout budget. */
  public synchronized void abortPreparedStart() throws IOException {
    if (launchState == LaunchState.TERMINAL) {
      return;
    }
    if (launchState == LaunchState.RETIREMENT_PENDING
        && !(windowsCompatibilityLaunch && interpreterProcessLauncher != null)) {
      throw new IOException(
          "Interpreter launch retirement remains pending", launchRetirementFailure);
    }
    InterpreterProcessLauncher launcher = interpreterProcessLauncher;
    IOException failure = null;
    if (windowsCompatibilityLaunch && launcher != null) {
      // A Windows locator is not a POSIX process-group identity. Retire only through the exact
      // ProcessLauncher object retained from creation, and never mint a new abort budget.
      if (reservedLaunchDeadlineNanos == 0
          || System.nanoTime() >= reservedLaunchDeadlineNanos) {
        markProviderIdentityRetirementPending();
        launchState = LaunchState.RETIREMENT_PENDING;
        launchRetirementFailure = new IOException(
            "Windows interpreter launch deadline expired before launcher retirement");
        failure = launchRetirementFailure;
      } else {
        try {
          markProviderIdentityRetirementPending();
          launchState = LaunchState.RETIREMENT_PENDING;
          launcherCleanupPerformed = true;
          launcher.stop();
          launcher.waitForTerminationUntil(reservedLaunchDeadlineNanos);
          if (reservedLaunchIdentity != null) {
            launcher.waitForExactProcessIdentityTerminationUntil(
                reservedLaunchIdentity.getLocator(), reservedLaunchDeadlineNanos);
          }
          launchState = LaunchState.TERMINAL;
          interpreterProcessLauncher = null;
          markProviderIdentityTerminal();
        } catch (IOException | RuntimeException e) {
          IOException retirementFailure = e instanceof IOException
              ? (IOException) e
              : new IOException("Windows interpreter launcher retirement failed", e);
          markProviderIdentityRetirementPending();
          launchState = LaunchState.RETIREMENT_PENDING;
          launchRetirementFailure = retirementFailure;
          failure = retirementFailure;
        }
      }
    } else if (reservedLaunchIdentity != null && reservedLaunchDeadlineNanos != 0) {
      try {
        new InterpreterProcessRetirementService().retire(
            reservedLaunchIdentity, reservedLaunchDeadlineNanos);
        launchState = LaunchState.TERMINAL;
        interpreterProcessLauncher = null;
        if (isProviderRetirementPending()) {
          markProviderIdentityTerminal();
        }
      } catch (IOException e) {
        launchState = LaunchState.RETIREMENT_PENDING;
        launchRetirementFailure = e;
        failure = e;
      }
    } else if (launcher != null && !launcherCleanupPerformed) {
      if (reservedLaunchDeadlineNanos != 0
          && System.nanoTime() >= reservedLaunchDeadlineNanos) {
        markProviderIdentityRetirementPending();
        launchState = LaunchState.RETIREMENT_PENDING;
        launchRetirementFailure = new IOException(
            "Interpreter launch deadline expired before pre-identity cleanup");
        failure = launchRetirementFailure;
      } else {
        // Before an exact child identity exists, the retained Process object is the only non-ABA
        // authority available. Stop it only inside the original launch budget.
        markProviderIdentityRetirementPending();
        launchState = LaunchState.RETIREMENT_PENDING;
        try {
          launcherCleanupPerformed = true;
          launcher.stop();
          launcher.waitForTerminationUntil(reservedLaunchDeadlineNanos == 0
              ? deadlineAfterMillis(getConnectTimeout()) : reservedLaunchDeadlineNanos);
          launchState = LaunchState.TERMINAL;
          interpreterProcessLauncher = null;
          markProviderIdentityTerminal();
        } catch (IOException | RuntimeException e) {
          IOException retirementFailure = e instanceof IOException
              ? (IOException) e
              : new IOException("Interpreter launcher retirement failed", e);
          markProviderIdentityRetirementPending();
          launchState = LaunchState.RETIREMENT_PENDING;
          launchRetirementFailure = retirementFailure;
          failure = retirementFailure;
        }
      }
    }
    cleanupLaunchFiles();
    if (failure != null) {
      throw failure;
    }
  }

  public synchronized long getReservedLaunchDeadlineNanos() {
    return reservedLaunchDeadlineNanos;
  }

  public synchronized long getReservedAdmissionDeadlineNanos() {
    return reservedAdmissionDeadlineNanos;
  }

  public synchronized boolean isPreparedLaunchIdentityCurrent(String expectedIdentity) {
    return interpreterProcessLauncher != null
        && interpreterProcessLauncher.isLaunchedProcessIdentityCurrent(expectedIdentity);
  }

  private void launch(String userName, Map<String, String> launchEnvironment) {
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

    interpreterProcessLauncher = new InterpreterProcessLauncher(cmdLine, launchEnvironment);
    interpreterProcessLauncher.launch();
  }

  private void validateReadyProcess() throws IOException {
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
  }

  private void detectAndMonitorYarnApplication() {
    if (isHadoopClientAvailable()) {
      String launchOutput = interpreterProcessLauncher.getProcessLaunchOutput();
      Matcher m = YARN_APP_PATTER.matcher(launchOutput);
      if (m.find()) {
        yarnApplicationId = ConverterUtils.toApplicationId(m.group(1));
        LOGGER.info("Detected yarn app: {}, add it to YarnAppMonitor", yarnApplicationId);
        YarnAppMonitor.get().addYarnApp(yarnApplicationId, this);
      }
    }
  }

  private void validateReservedLaunchProvider(String userName) throws IOException {
    if (isUserImpersonated() && !"anonymous".equals(userName)) {
      throw new IOException("Reserved secure launch does not support interpreter impersonation");
    }
    if (Boolean.parseBoolean(getEnv().getOrDefault("ZEPPELIN_SPARK_YARN_CLUSTER", "false"))
        || getEnv().containsKey("ZEPPELIN_FLINK_APPLICATION_MODE")
        || "yarn".equalsIgnoreCase(getEnv().get("ZEPPELIN_INTERPRETER_LAUNCHER"))) {
      throw new IOException("Reserved secure launch requires a local interpreter incarnation");
    }
    if (isWindows()) {
      throw new IOException("Reserved secure launch is unavailable on Windows");
    }
  }

  private Map<String, String> prepareCredentialEnvironment() throws IOException {
    String callbackToken = getEnv().remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    String commandToken = getEnv().remove(InterpreterRpcSasl.COMMAND_TOKEN_ENV);
    Map<String, String> environment = new HashMap<>(getEnv());
    if (callbackToken == null || !callbackToken.matches("[A-Za-z0-9_-]{43}")
        || commandToken == null || !commandToken.matches("[A-Za-z0-9_-]{43}")) {
      throw new IOException("Interpreter bootstrap credentials are unavailable");
    }
    Path parent = Paths.get(environment.getOrDefault(
        "ZEPPELIN_PID_DIR", System.getProperty("java.io.tmpdir")));
    try {
      launchCredentialDirectory = FileUtils.createOwnerOnlyTempDirectory(
          parent, "zeppelin-launch-");
      Path credentialFile = launchCredentialDirectory.resolve("credential");
      FileUtils.atomicWriteToFile(callbackToken + "\n" + commandToken + "\n",
          credentialFile.toFile(),
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      environment.put(InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV,
          credentialFile.toString());
      return environment;
    } catch (IOException | RuntimeException e) {
      cleanupLaunchFiles();
      throw e;
    }
  }

  private void addReservedLaunchGate(Map<String, String> environment) {
    reservedLaunchGate = launchCredentialDirectory.resolve("release");
    reservedProcessGroupFile = launchCredentialDirectory.resolve("process-group");
    environment.put(InterpreterRpcSasl.LAUNCH_GATE_ENV, reservedLaunchGate.toString());
    environment.put(org.apache.zeppelin.interpreter.util.ProcessLauncher.PROCESS_GROUP_FILE_ENV,
        reservedProcessGroupFile.toString());
    long remainingNanos = Math.max(1, reservedAdmissionDeadlineNanos - System.nanoTime());
    long remainingMillis = Math.max(1,
        TimeUnit.NANOSECONDS.toMillis(remainingNanos - 1) + 1);
    long nowMillis = System.currentTimeMillis();
    long deadlineEpochMillis = nowMillis + remainingMillis;
    if (deadlineEpochMillis < nowMillis) {
      deadlineEpochMillis = Long.MAX_VALUE;
    }
    environment.put(InterpreterRpcSasl.LAUNCH_GATE_DEADLINE_ENV,
        Long.toString(deadlineEpochMillis));
  }

  private void cleanupLaunchFiles() {
    Path directory = launchCredentialDirectory;
    if (directory == null) {
      return;
    }
    try {
      Files.deleteIfExists(directory.resolve("release"));
      Files.deleteIfExists(directory.resolve("process-group"));
      Files.deleteIfExists(directory.resolve("credential"));
      Files.deleteIfExists(directory);
    } catch (IOException e) {
      LOGGER.warn("Unable to remove reserved interpreter launch files", e);
    }
    launchCredentialDirectory = null;
    reservedLaunchGate = null;
    reservedProcessGroupFile = null;
  }

  private static long deadlineAfterMillis(long timeoutMillis) {
    long now = System.nanoTime();
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMillis));
    long deadline = now + timeoutNanos;
    return deadline < now ? Long.MAX_VALUE : deadline;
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
    // for yarn cluster it may be transitioned from COMPLETED to RUNNING.
    interpreterProcessLauncher.onProcessRunning();
  }

  @Override
  public void processStopped(String errorMessage) {
    // The launcher reports only the root exit. Keep durable retirement pending until stop() has
    // exhausted the recorded process-group contract. A child that creates a new session is outside
    // that portable contract; THREAT_MODEL.md records the remaining release-policy boundary.
    if (windowsCompatibilityLaunch) {
      markProviderIdentityRetirementPending();
      notifyRetirementPending();
      return;
    }
    super.processStopped(errorMessage);
  }

  @Override
  public void stop() {
    if (windowsCompatibilityLaunch) {
      stopWindowsCompatibility();
      return;
    }
    boolean terminal = false;
    InterpreterProcessLauncher launcher = interpreterProcessLauncher;
    // Every explicit reconciliation attempt receives a fresh bounded budget while retaining the
    // original admitted provider identity. An expired launch budget must not permanently disable
    // in-process retirement retries.
    long retirementDeadline = deadlineAfterMillis(Math.max(
        getConnectTimeout(), RemoteInterpreterServer.DEFAULT_SHUTDOWN_TIMEOUT + 500L));
    try {
      super.close();
      if (launcher == null) {
        terminal = true;
        return;
      }
      InterpreterProcessLaunchIdentity identity = reservedLaunchIdentity;
      if (identity == null
          || !InterpreterProcessLaunchIdentity.LOCAL_PROCESS.equals(identity.getProvider())) {
        throw new IOException(
            "Exact local interpreter process identity is unavailable for retirement");
      }
      InterpreterProcessRetirementService.PreparedRetirement retirement =
          new InterpreterProcessRetirementService().prepare(identity, retirementDeadline);
      retirement.retire(retirementDeadline);
      interpreterProcessLauncher = null;
      launchState = LaunchState.TERMINAL;
      terminal = true;
      LOGGER.info("Recorded process group for interpreter group {} is terminated",
          getInterpreterGroupId());
    } catch (IOException e) {
      throw new UncheckedIOException(
          "Interpreter process-group retirement remains pending", e);
    } finally {
      if (terminal) {
        markProviderIdentityTerminal();
        notifyTermination();
      } else {
        notifyRetirementPending();
      }
    }
  }

  private void stopWindowsCompatibility() {
    InterpreterProcessLauncher launcher = interpreterProcessLauncher;
    long deadlineNanos = deadlineAfterMillis(Math.max(
        getConnectTimeout(), RemoteInterpreterServer.DEFAULT_SHUTDOWN_TIMEOUT + 500L));
    boolean terminal = false;
    markProviderIdentityRetirementPending();
    try {
      if (isRunning()) {
        try {
          callRemoteFunction(client -> {
            client.shutdown();
            return null;
          });
        } catch (Exception e) {
          LOGGER.warn("Unable to request a clean Windows interpreter shutdown", e);
        }
      }
      super.close();
      if (launcher != null) {
        launcher.stop();
        launcher.waitForTerminationUntil(deadlineNanos);
        if (reservedLaunchIdentity != null) {
          launcher.waitForExactProcessIdentityTerminationUntil(
              reservedLaunchIdentity.getLocator(), deadlineNanos);
        }
      }
      interpreterProcessLauncher = null;
      launchState = LaunchState.TERMINAL;
      terminal = true;
      LOGGER.info("Windows interpreter launcher for group {} is terminated",
          getInterpreterGroupId());
    } catch (IOException | RuntimeException e) {
      IOException retirementFailure = e instanceof IOException
          ? (IOException) e
          : new IOException("Windows interpreter launcher termination failed", e);
      throw new UncheckedIOException(
          "Windows interpreter launcher termination remains pending", retirementFailure);
    } finally {
      if (terminal) {
        markProviderIdentityTerminal();
        notifyTermination();
      } else {
        notifyRetirementPending();
      }
    }
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").startsWith("Windows");
  }

  @VisibleForTesting
  public String getInterpreterRunner() {
    return interpreterRunner;
  }

  @VisibleForTesting
  void setWindowsCompatibilityLauncherForTesting(InterpreterProcessLauncher launcher) {
    this.interpreterProcessLauncher = launcher;
    this.windowsCompatibilityLaunch = true;
    markProviderIdentityRetirementPending();
  }

  @VisibleForTesting
  void setWindowsPreparedLaunchForTesting(InterpreterProcessLauncher launcher,
                                          InterpreterProcessLaunchIdentity identity,
                                          long deadlineNanos) {
    setWindowsCompatibilityLauncherForTesting(launcher);
    this.reservedLaunchIdentity = identity;
    this.reservedLaunchDeadlineNanos = deadlineNanos;
  }

  @VisibleForTesting
  void setWindowsPreIdentityLaunchForTesting(InterpreterProcessLauncher launcher,
                                             long deadlineNanos) {
    setWindowsCompatibilityLauncherForTesting(launcher);
    this.reservedLaunchDeadlineNanos = deadlineNanos;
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
  public String getProviderIdentity() {
    InterpreterProcessLaunchIdentity reservedIdentity = reservedLaunchIdentity;
    if (reservedIdentity != null) {
      return reservedIdentity.getLocator();
    }
    org.apache.hadoop.yarn.api.records.ApplicationId appId = detectYarnApplicationId();
    if (appId != null) {
      return YarnAppMonitor.get().getApplicationIdentity(appId, this);
    }
    return interpreterProcessLauncher == null
        ? super.getProviderIdentity() : localProcessIdentityOrRestoredIdentity();
  }

  @Override
  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    if (expectedIdentity == null) {
      return false;
    }
    org.apache.hadoop.yarn.api.records.ApplicationId appId = detectYarnApplicationId();
    if (appId != null) {
      return expectedIdentity.equals(YarnAppMonitor.get().getApplicationIdentity(appId, this))
          && isAuthenticatedCommandEndpointCurrent();
    }
    if (interpreterProcessLauncher != null
        && interpreterProcessLauncher.isProcessIdentityCurrent(
            expectedIdentity, RemoteInterpreterServer.class.getName(), getInterpreterGroupId())) {
      return isAuthenticatedCommandEndpointCurrent();
    }
    return super.isProviderIdentityCurrent(expectedIdentity);
  }

  private String localProcessIdentityOrRestoredIdentity() {
    String localIdentity = interpreterProcessLauncher.getProcessIdentity(
        RemoteInterpreterServer.class.getName(), getInterpreterGroupId());
    return localIdentity == null ? super.getProviderIdentity() : localIdentity;
  }

  private org.apache.hadoop.yarn.api.records.ApplicationId detectYarnApplicationId() {
    if (yarnApplicationId != null || interpreterProcessLauncher == null
        || !isHadoopClientAvailable()) {
      return yarnApplicationId;
    }
    Matcher matcher = YARN_APP_PATTER.matcher(
        interpreterProcessLauncher.getProcessLaunchOutput());
    if (matcher.find()) {
      yarnApplicationId = ConverterUtils.toApplicationId(matcher.group(1));
      YarnAppMonitor.get().addYarnApp(yarnApplicationId, this);
    }
    return yarnApplicationId;
  }

  @Override
  public String getErrorMessage() {
    return this.interpreterProcessLauncher != null
        ? this.interpreterProcessLauncher.getErrorMessage()
        : "";
  }

  class InterpreterProcessLauncher extends ProcessLauncher {

    public InterpreterProcessLauncher(CommandLine commandLine, Map<String, String> envs) {
      super(commandLine, envs);
    }

    @Override
    public void waitForReady(int timeout) {
      waitForReadyUntil(deadlineAfterMillis(timeout));
    }

    public void waitForReadyUntil(long absoluteDeadlineNanos) {
      synchronized (this) {
        // RUNNING means interpreter process notify zeppelin-server (onProcessRunning is called)
        // it is in RUNNING state.
        // TERMINATED means the launcher fail to launch interpreter process.
        while (state != State.RUNNING && state != State.TERMINATED
                && !Thread.currentThread().isInterrupted()) {
          long remainingNanos = absoluteDeadlineNanos - System.nanoTime();
          if (remainingNanos <= 0) {
            LOGGER.warn("Ready timeout reached");
            break;
          }
          try {
            TimeUnit.NANOSECONDS.timedWait(this, remainingNanos);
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
        ExecRemoteInterpreterProcess.this.processStopped(
            "Interpreter process exited with status " + exitValue);
      } else {
        transition(State.COMPLETED);
        if (!isSparkYarnClusterMode() && !isFlinkApplicationMode()) {
          ExecRemoteInterpreterProcess.this.processStopped(
              "Interpreter process exited cleanly");
        }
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
      ExecRemoteInterpreterProcess.this.processStopped(
          "Interpreter process failed: " + e.getMessage());
      synchronized (this) {
        notifyAll();
      }
    }
  }
}
