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

package org.apache.zeppelin.interpreter.util;

import org.apache.commons.exec.CommandLine;
import org.apache.commons.exec.DefaultExecutor;
import org.apache.commons.exec.ExecuteException;
import org.apache.commons.exec.ExecuteResultHandler;
import org.apache.commons.exec.ExecuteWatchdog;
import org.apache.commons.exec.LogOutputStream;
import org.apache.commons.exec.PumpStreamHandler;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.zeppelin.interpreter.InterpreterContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Abstract class for launching java process.
 */
public abstract class ProcessLauncher implements ExecuteResultHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(ProcessLauncher.class);
  public static final String PROCESS_GROUP_FILE_ENV =
      "ZEPPELIN_INTERPRETER_PROCESS_GROUP_FILE";

  public enum State {
    NEW,
    LAUNCHED,
    RUNNING,
    TERMINATED,
    COMPLETED
  }

  private CommandLine commandLine;
  private Map<String, String> envs;
  private ExecuteWatchdog watchdog;
  private volatile Process process;
  private ProcessLogOutputStream processOutput;
  protected String errorMessage = null;
  protected volatile State state = State.NEW;
  private boolean launchTimeout = false;

  public ProcessLauncher(CommandLine commandLine,
                         Map<String, String> envs) {
    this.commandLine = commandLine;
    this.envs = envs;
    this.processOutput = new ProcessLogOutputStream();
  }

  public ProcessLauncher(CommandLine commandLine,
                         Map<String, String> envs,
                         ProcessLogOutputStream processLogOutput) {
    this.commandLine = commandLine;
    this.envs = envs;
    this.processOutput = processLogOutput;
  }

  /**
   * In some cases we need to redirect process output to paragraph's InterpreterOutput.
   * @param redirectedContext
   */
  public void setRedirectedContext(InterpreterContext redirectedContext) {
    if (redirectedContext != null) {
      LOGGER.info("Start to redirect process output to interpreter output");
    } else {
      LOGGER.info("Stop to redirect process output to interpreter output");
    }
    this.processOutput.redirectedContext = redirectedContext;
  }

  public void launch() {
    DefaultExecutor executor = new DefaultExecutor() {
      @Override
      protected Process launch(CommandLine command,
                               Map<String, String> environment,
                               File workingDirectory) throws IOException {
        Process launched = super.launch(command, environment, workingDirectory);
        process = launched;
        Instant start = launched.info().startInstant().orElse(null);
        if (start == null) {
          launched.destroyForcibly();
          throw new IOException("Unable to establish interpreter process birth identity");
        }
        return launched;
      }
    };
    executor.setStreamHandler(new PumpStreamHandler(processOutput));
    this.watchdog = new ExecuteWatchdog(ExecuteWatchdog.INFINITE_TIMEOUT);
    executor.setWatchdog(watchdog);
    try {
      executor.execute(commandLine, envs, this);
      transition(State.LAUNCHED);
      LOGGER.info("Process is launched: {}", commandLine);
    } catch (IOException e) {
      this.processOutput.stopCatchLaunchOutput();
      LOGGER.error("Fail to launch process: {}", commandLine, e);
      transition(State.TERMINATED);
      errorMessage = e.getMessage();
    }
  }

  public abstract void waitForReady(int timeout);

  public void transition(State state) {
    this.state = state;
    LOGGER.info("Process state is transitioned to {}", state);
  }

  public void onTimeout() {
    LOGGER.warn("Process launch is time out.");
    launchTimeout = true;
    stop();
  }

  public void onProcessRunning() {
    transition(State.RUNNING);
  }

  @Override
  public void onProcessComplete(int exitValue) {
    LOGGER.warn("Process is exited with exit value {}", exitValue);
    if (exitValue == 0) {
      transition(State.COMPLETED);
    } else {
      transition(State.TERMINATED);
    }
  }

  @Override
  public void onProcessFailed(ExecuteException e) {
    LOGGER.warn("Process with cmd {} is failed due to", commandLine, e);
    LOGGER.warn("Process ErrorMessage: \n{}", getErrorMessage());
    errorMessage = ExceptionUtils.getStackTrace(e);
    transition(State.TERMINATED);
  }

  public String getErrorMessage() {
    if (!StringUtils.isBlank(processOutput.getProcessExecutionOutput())) {
      return processOutput.getProcessExecutionOutput();
    } else {
      return this.errorMessage;
    }
  }

  public String getProcessLaunchOutput() {
    return this.processOutput.getProcessExecutionOutput();
  }

  public boolean isLaunchTimeout() {
    return launchTimeout;
  }

  public boolean isAlive() {
    return state != State.TERMINATED && state != State.COMPLETED;
  }

  public boolean isRunning() {
    return this.state == State.RUNNING;
  }

  /**
   * Returns the immutable birth identity of the process created by {@link #launch()}.
   *
   * <p>The standard Unix interpreter runner waits behind an owner-only release gate and then
   * replaces itself with the interpreter JVM using {@code exec}. The operating-system PID and
   * start instant therefore identify both the gated reservation and the eventual JVM without a
   * process-start/metadata-persist crash window.
   */
  public String getLaunchedProcessIdentity() {
    Process launched = process;
    if (launched == null || !launched.isAlive()) {
      return null;
    }
    Optional<Instant> start = launched.info().startInstant();
    return start.map(instant -> "local:" + launched.pid() + ":"
        + instant.getEpochSecond() + ":" + instant.getNano())
        .orElse(null);
  }

  /**
   * Waits for the gated runner to publish the child process group that exists before admission.
   * The supervisor launched by Commons Exec is deliberately not the durable authority: its child
   * is a process-group leader, so re-parented descendants that remain in that group stay
   * discoverable after either the supervisor or the group leader exits. This does not contain a
   * descendant that creates a different process group/session.
   */
  public String waitForLaunchedProcessGroupIdentity(long deadlineNanos) throws IOException {
    String groupFileName = envs.get(PROCESS_GROUP_FILE_ENV);
    if (StringUtils.isBlank(groupFileName)) {
      throw new IOException("Interpreter process-group record is unavailable");
    }
    Path groupFile = Path.of(groupFileName);
    while (System.nanoTime() < deadlineNanos && isAlive()) {
      if (Files.exists(groupFile) && !Files.isSymbolicLink(groupFile)) {
        org.apache.zeppelin.util.FileUtils.verifyOwnerOnlyFile(
            groupFile,
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        if (Files.size(groupFile) > 128) {
          throw new IOException("Interpreter process-group record is invalid");
        }
        String[] fields = Files.readString(groupFile, StandardCharsets.UTF_8)
            .trim().split(":", -1);
        try {
          if (fields.length != 2) {
            throw new NumberFormatException("wrong field count");
          }
          long leaderPid = Long.parseLong(fields[0]);
          long processGroupId = Long.parseLong(fields[1]);
          if (leaderPid < 1 || processGroupId != leaderPid) {
            throw new NumberFormatException("invalid process-group leader");
          }
          Optional<ProcessHandle> leader = ProcessHandle.of(leaderPid);
          Optional<Instant> start = leader.flatMap(handle -> handle.info().startInstant());
          if (leader.map(ProcessHandle::isAlive).orElse(false)
              && start.isPresent() && isDescendantOfLaunchedProcess(leaderPid)) {
            return "local-group:" + leaderPid + ":" + start.get().getEpochSecond()
                + ":" + start.get().getNano() + ":" + processGroupId;
          }
        } catch (NumberFormatException e) {
          throw new IOException("Interpreter process-group record is invalid", e);
        }
      }
      try {
        TimeUnit.MILLISECONDS.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while identifying interpreter process group", e);
      }
    }
    throw new IOException("Unable to identify interpreter process group before deadline");
  }

  /** Returns true only while the originally launched PID and birth time are still current. */
  public boolean isLaunchedProcessIdentityCurrent(String expectedIdentity) {
    if (expectedIdentity == null || !expectedIdentity.startsWith("local-group:")) {
      return expectedIdentity != null && expectedIdentity.equals(getLaunchedProcessIdentity());
    }
    String[] fields = expectedIdentity.split(":", -1);
    try {
      if (fields.length != 5) {
        return false;
      }
      long leaderPid = Long.parseLong(fields[1]);
      Instant expectedStart = Instant.ofEpochSecond(
          Long.parseLong(fields[2]), Integer.parseInt(fields[3]));
      long processGroupId = Long.parseLong(fields[4]);
      Optional<ProcessHandle> leader = ProcessHandle.of(leaderPid);
      return leaderPid == processGroupId
          && leader.map(ProcessHandle::isAlive).orElse(false)
          && leader.flatMap(handle -> handle.info().startInstant())
              .map(expectedStart::equals).orElse(false)
          && isDescendantOfLaunchedProcess(leaderPid);
    } catch (RuntimeException e) {
      return false;
    }
  }

  private boolean isDescendantOfLaunchedProcess(long processId) {
    Process launched = process;
    if (launched == null || !launched.isAlive()) {
      return false;
    }
    try (Stream<ProcessHandle> descendants = launched.descendants()) {
      return descendants.anyMatch(handle -> handle.pid() == processId);
    }
  }

  /** Returns the exact live descendant that is executing the requested interpreter main class. */
  public String getProcessIdentity(String mainClass, String interpreterGroupId) {
    Process root = process;
    if (root == null || StringUtils.isAnyBlank(mainClass, interpreterGroupId)) {
      return null;
    }
    List<ProcessHandle> matches = new ArrayList<>();
    try (Stream<ProcessHandle> candidates = Stream.concat(
        Stream.of(root.toHandle()), root.descendants())) {
      candidates.filter(ProcessHandle::isAlive)
          .filter(handle -> matchesInterpreter(handle.info(), mainClass, interpreterGroupId))
          .forEach(matches::add);
    }
    if (matches.size() != 1) {
      return null;
    }
    ProcessHandle match = matches.get(0);
    Optional<Instant> start = match.info().startInstant();
    return start.map(instant -> "local:" + match.pid() + ":"
        + instant.getEpochSecond() + ":" + instant.getNano())
        .orElse(null);
  }

  public String waitForProcessIdentity(String mainClass,
                                       String interpreterGroupId,
                                       long deadlineNanos) throws IOException {
    while (System.nanoTime() < deadlineNanos && isAlive()) {
      String identity = getProcessIdentity(mainClass, interpreterGroupId);
      if (identity != null) {
        return identity;
      }
      try {
        TimeUnit.MILLISECONDS.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while identifying interpreter process", e);
      }
    }
    throw new IOException("Unable to identify the exact interpreter process before deadline");
  }

  public boolean isProcessIdentityCurrent(String expectedIdentity,
                                          String mainClass,
                                          String interpreterGroupId) {
    return expectedIdentity != null
        && expectedIdentity.equals(getProcessIdentity(mainClass, interpreterGroupId));
  }

  /**
   * Checks an already attested local PID/birth identity without relying on launcher ancestry.
   *
   * <p>This is required on Windows where the launcher root can exit before the reserved Java
   * child. PID plus start instant prevents an ABA replacement from satisfying the check.</p>
   */
  public boolean isExactProcessIdentityCurrent(String expectedIdentity) {
    if (expectedIdentity == null || !expectedIdentity.startsWith("local:")) {
      return false;
    }
    String[] fields = expectedIdentity.split(":", -1);
    try {
      if (fields.length != 4) {
        return false;
      }
      long pid = Long.parseLong(fields[1]);
      Instant expectedStart = Instant.ofEpochSecond(
          Long.parseLong(fields[2]), Integer.parseInt(fields[3]));
      Optional<ProcessHandle> processHandle = ProcessHandle.of(pid);
      return processHandle.map(ProcessHandle::isAlive).orElse(false)
          && processHandle.flatMap(handle -> handle.info().startInstant())
              .map(expectedStart::equals).orElse(false);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** Waits for the exact attested local process rather than only the launcher root. */
  public void waitForExactProcessIdentityTerminationUntil(String expectedIdentity,
                                                          long absoluteDeadlineNanos)
      throws IOException {
    while (isExactProcessIdentityCurrent(expectedIdentity)
        && System.nanoTime() < absoluteDeadlineNanos) {
      try {
        TimeUnit.MILLISECONDS.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while retiring exact interpreter process", e);
      }
    }
    if (isExactProcessIdentityCurrent(expectedIdentity)) {
      throw new IOException("Exact interpreter process did not stop before deadline");
    }
  }

  private static boolean matchesInterpreter(ProcessHandle.Info info,
                                            String mainClass,
                                            String interpreterGroupId) {
    Optional<String> command = info.command();
    if (command.isEmpty()) {
      return false;
    }
    String executable = new File(command.get()).getName();
    if (!"java".equalsIgnoreCase(executable) && !"java.exe".equalsIgnoreCase(executable)) {
      return false;
    }
    Optional<String[]> arguments = info.arguments();
    if (arguments.isPresent()) {
      List<String> values = Arrays.asList(arguments.get());
      return values.contains(mainClass) && values.contains(interpreterGroupId);
    }
    return false;
  }

  public void stop() {
    Process current = process;
    if (current != null) {
      try (Stream<ProcessHandle> descendants = current.descendants()) {
        descendants.forEach(ProcessHandle::destroyForcibly);
      }
    }
    if (watchdog != null && isAlive()) {
      watchdog.destroyProcess();
      watchdog = null;
    }
  }

  /** Waits for the retained pre-identity process without creating another timeout budget. */
  public void waitForTerminationUntil(long absoluteDeadlineNanos) throws IOException {
    Process current = process;
    while (current != null && current.isAlive() && System.nanoTime() < absoluteDeadlineNanos) {
      try {
        TimeUnit.MILLISECONDS.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("Interrupted while retiring interpreter launcher", e);
      }
    }
    if (current != null && current.isAlive()) {
      throw new IOException("Interpreter launcher did not stop before deadline");
    }
  }

  public void stopCatchLaunchOutput() {
    processOutput.stopCatchLaunchOutput();
  }

  public static class ProcessLogOutputStream extends LogOutputStream {

    private boolean catchLaunchOutput = true;
    private StringBuilder launchOutput = new StringBuilder();
    private InterpreterContext redirectedContext;

    public void stopCatchLaunchOutput() {
      this.catchLaunchOutput = false;
    }

    public String getProcessExecutionOutput() {
      return launchOutput.toString();
    }

    @Override
    protected void processLine(String s, int i) {
      // print Interpreter launch command for diagnose purpose
      if (s.startsWith("[INFO]")) {
        LOGGER.info(s);
      } else {
        LOGGER.debug("Process Output: {}", s);
      }
      if (catchLaunchOutput) {
        launchOutput.append(s + "\n");
      }
      if (redirectedContext != null) {
        try {
          redirectedContext.out.write(s + "\n");
        } catch (IOException e) {
          LOGGER.error("unable to write to redirectedContext", e);
        }
      }
    }
  }
}
