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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterpreterShellScriptTest {

  private static final String CALLBACK_TOKEN = "c".repeat(43);
  private static final String COMMAND_TOKEN = "m".repeat(43);

  private static void installCredentialFile(Map<String, String> environment, Path directory)
      throws Exception {
    Path credentialFile = directory.resolve("bootstrap-credential");
    Files.writeString(credentialFile, CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n",
        StandardCharsets.UTF_8);
    environment.put("ZEPPELIN_INTERPRETER_CREDENTIAL_FILE", credentialFile.toString());
    environment.remove("ZEPPELIN_INTERPRETER_EVENT_TOKEN");
    environment.remove("ZEPPELIN_INTERPRETER_COMMAND_TOKEN");
  }

  @Test
  void doesNotEvaluateDownloaderArguments(
      @TempDir Path temporaryDirectory) throws Exception {
    Path zeppelinHome = Paths.get("..").toAbsolutePath().normalize();
    Path javaHome = Files.createDirectories(temporaryDirectory.resolve("java-home/bin"))
        .getParent();
    Path captureFile = temporaryDirectory.resolve("java-arguments");
    Path fakeJava = javaHome.resolve("bin/java");
    Files.writeString(fakeJava,
        "#!/bin/bash\n"
            + "if [[ \"$1\" == \"-version\" ]]; then\n"
            + "  echo 'openjdk version \"11.0.0\"' >&2\n"
            + "  exit 0\n"
            + "fi\n"
            + "printf 'BEGIN\\n' >> \"${CAPTURE_FILE}\"\n"
            + "printf '<%s>\\n' \"$@\" >> \"${CAPTURE_FILE}\"\n"
            + "printf 'END\\n' >> \"${CAPTURE_FILE}\"\n",
        StandardCharsets.UTF_8);
    fakeJava.toFile().setExecutable(true);

    Path classpathMarker = temporaryDirectory.resolve("classpath-injected");
    Path classpathOverridesMarker = temporaryDirectory.resolve("classpath-overrides-injected");
    Path javaOptionsMarker = temporaryDirectory.resolve("java-options-injected");
    Path memoryMarker = temporaryDirectory.resolve("memory-injected");
    Path wildcardDirectory = Files.createDirectory(temporaryDirectory.resolve("wildcard jars"));
    Files.write(wildcardDirectory.resolve("dependency.jar"), new byte[] {1});
    String maliciousClasspath = wildcardDirectory + "/*;touch " + classpathMarker + ";";
    String maliciousClasspathOverrides =
        "override;touch " + classpathOverridesMarker + ";";
    String maliciousJavaOptions = "-Dsafe=true $(touch " + javaOptionsMarker + ")";
    String maliciousMemory = "-Xmx128m;touch " + memoryMarker + ";";

    Path confDirectory = Files.createDirectory(temporaryDirectory.resolve("conf"));
    Path interpreterDirectory = Files.createDirectory(temporaryDirectory.resolve("test"));
    Path localRepository = Files.createDirectory(temporaryDirectory.resolve("local-repo"));
    Path logDirectory = Files.createDirectory(temporaryDirectory.resolve("logs"));
    Path pidDirectory = Files.createDirectory(temporaryDirectory.resolve("run"));

    ProcessBuilder processBuilder = new ProcessBuilder(
        zeppelinHome.resolve("bin/interpreter.sh").toString(),
        "-p", "12345",
        "-r", ":",
        "-i", "group-id",
        "-d", interpreterDirectory.toString(),
        "-l", localRepository.toString(),
        "-g", "test");
    processBuilder.redirectErrorStream(true);
    Map<String, String> environment = processBuilder.environment();
    environment.put("JAVA_HOME", javaHome.toString());
    environment.put("ZEPPELIN_HOME", zeppelinHome.toString());
    environment.put("ZEPPELIN_CONF_DIR", confDirectory.toString());
    environment.put("ZEPPELIN_LOG_DIR", logDirectory.toString());
    environment.put("ZEPPELIN_PID_DIR", pidDirectory.toString());
    environment.put("INTERPRETER_GROUP_ID", "group-id");
    installCredentialFile(environment, pidDirectory);
    environment.put("CAPTURE_FILE", captureFile.toString());
    environment.put("ZEPPELIN_INTP_CLASSPATH", maliciousClasspath);
    environment.put("ZEPPELIN_INTP_CLASSPATH_OVERRIDES", maliciousClasspathOverrides);
    environment.put("ZEPPELIN_INTP_JAVA_OPTS", maliciousJavaOptions);
    environment.put("ZEPPELIN_INTP_MEM", maliciousMemory);

    Process process = processBuilder.start();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

    assertEquals(0, process.exitValue(), output);
    assertFalse(Files.exists(classpathMarker), output);
    assertFalse(Files.exists(classpathOverridesMarker), output);
    assertFalse(Files.exists(javaOptionsMarker), output);
    assertFalse(Files.exists(memoryMarker), output);
    List<String> capturedArguments = Files.readAllLines(captureFile, StandardCharsets.UTF_8);
    assertEquals(2, capturedArguments.stream().filter("BEGIN"::equals).count(),
        capturedArguments.toString());
    assertEquals(2, capturedArguments.stream().filter("<-Dsafe=true>"::equals).count(),
        capturedArguments.toString());
    assertEquals(2, capturedArguments.stream().filter("<$(touch>"::equals).count(),
        capturedArguments.toString());
    assertEquals(2, capturedArguments.stream()
        .filter(argument -> argument.startsWith("<" + maliciousClasspathOverrides + ":"))
        .filter(argument -> argument.contains(maliciousClasspath))
        .count(), capturedArguments.toString());
    assertTrue(capturedArguments.contains("<-Xmx128m;touch>"), capturedArguments.toString());
  }

  @Test
  void storesImpersonatedCredentialsInOwnerOnlyFileWithoutLoggingThem(
      @TempDir Path temporaryDirectory) throws Exception {
    Path zeppelinHome = Paths.get("..").toAbsolutePath().normalize();
    Path fakeJavaHome = Files.createDirectories(temporaryDirectory.resolve("java-home/bin"))
        .getParent();
    Path captureFile = temporaryDirectory.resolve("java-capture");
    Path fakeJava = fakeJavaHome.resolve("bin/java");
    Files.writeString(fakeJava,
        "#!/bin/bash\n"
            + "if [[ \"$1\" == \"-version\" ]]; then\n"
            + "  echo 'openjdk version \"11.0.0\"' >&2\n"
            + "  exit 0\n"
            + "fi\n"
            + "if [[ \"$*\" == *RemoteInterpreterDownloader* ]]; then\n"
            + "  exit 0\n"
            + "fi\n"
            + "printf '%s\\n' \"${ZEPPELIN_INTERPRETER_EVENT_TOKEN-}\" > \"${CAPTURE_FILE}\"\n"
            + "cat \"${ZEPPELIN_INTERPRETER_CREDENTIAL_FILE}\" >> \"${CAPTURE_FILE}\"\n"
            + "printf '%s\\n' \"$*\" >> \"${CAPTURE_FILE}\"\n",
        StandardCharsets.UTF_8);
    fakeJava.toFile().setExecutable(true);

    Path confDirectory = Files.createDirectory(temporaryDirectory.resolve("conf"));
    Files.writeString(confDirectory.resolve("zeppelin-env.sh"),
        "ZEPPELIN_IMPERSONATE_CMD=(bash -c)\n", StandardCharsets.UTF_8);
    Path interpreterDirectory = Files.createDirectory(temporaryDirectory.resolve("interpreter"));
    Path localRepo = Files.createDirectory(temporaryDirectory.resolve("local-repo"));
    Path logDirectory = Files.createDirectory(temporaryDirectory.resolve("logs"));
    Path pidDirectory = Files.createDirectory(temporaryDirectory.resolve("run"));

    ProcessBuilder processBuilder = new ProcessBuilder(
        zeppelinHome.resolve("bin/interpreter.sh").toString(),
        "-p", "12345",
        "-r", ":",
        "-i", "group-id",
        "-d", interpreterDirectory.toString(),
        "-l", localRepo.toString(),
        "-g", "test",
        "-u", "impersonated-user");
    processBuilder.redirectErrorStream(true);
    Map<String, String> environment = processBuilder.environment();
    environment.put("JAVA_HOME", fakeJavaHome.toString());
    environment.put("ZEPPELIN_HOME", zeppelinHome.toString());
    environment.put("ZEPPELIN_CONF_DIR", confDirectory.toString());
    environment.put("ZEPPELIN_LOG_DIR", logDirectory.toString());
    environment.put("ZEPPELIN_PID_DIR", pidDirectory.toString());
    environment.put("INTERPRETER_GROUP_ID", "group-id");
    installCredentialFile(environment, pidDirectory);
    environment.put("CAPTURE_FILE", captureFile.toString());

    Process process = processBuilder.start();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

    assertEquals(0, process.exitValue(), output);
    String capture = Files.readString(captureFile, StandardCharsets.UTF_8);
    assertTrue(capture.startsWith("\n" + CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n"));
    String command = capture.substring(capture.indexOf(COMMAND_TOKEN + "\n")
        + COMMAND_TOKEN.length() + 1);
    assertFalse(command.contains(CALLBACK_TOKEN));
    assertFalse(command.contains(COMMAND_TOKEN));
    assertFalse(output.contains(CALLBACK_TOKEN));
    assertFalse(output.contains(COMMAND_TOKEN));
  }

  @Test
  void reservedLaunchUsesPrecreatedFileWithoutCredentialEnvironment(
      @TempDir Path temporaryDirectory) throws Exception {
    Path zeppelinHome = Paths.get("..").toAbsolutePath().normalize();
    Path fakeJavaHome = Files.createDirectories(temporaryDirectory.resolve("java-home/bin"))
        .getParent();
    Path captureFile = temporaryDirectory.resolve("java-capture");
    Path downloaderCapture = temporaryDirectory.resolve("downloader-capture");
    Path fakeJava = fakeJavaHome.resolve("bin/java");
    Files.writeString(fakeJava,
        "#!/bin/bash\n"
            + "if [[ \"$1\" == \"-version\" ]]; then\n"
            + "  echo 'openjdk version \"11.0.0\"' >&2\n"
            + "  exit 0\n"
            + "fi\n"
            + "if [[ \"$*\" == *RemoteInterpreterDownloader* ]]; then\n"
            + "  printf '%s\\n' \"${ZEPPELIN_INTERPRETER_CREDENTIAL_FILE-}\""
            + " \"${ZEPPELIN_INTERPRETER_EVENT_TOKEN-}\""
            + " \"${ZEPPELIN_INTERPRETER_COMMAND_TOKEN-}\" > \"${DOWNLOAD_CAPTURE}\"\n"
            + "  exit 0\n"
            + "fi\n"
            + "printf '%s\\n' \"${ZEPPELIN_INTERPRETER_EVENT_TOKEN-}\" > \"${CAPTURE_FILE}\"\n"
            + "printf '%s\\n' \"${ZEPPELIN_INTERPRETER_COMMAND_TOKEN-}\" >> \"${CAPTURE_FILE}\"\n"
            + "cat \"${ZEPPELIN_INTERPRETER_CREDENTIAL_FILE}\" >> \"${CAPTURE_FILE}\"\n",
        StandardCharsets.UTF_8);
    fakeJava.toFile().setExecutable(true);

    Path confDirectory = Files.createDirectory(temporaryDirectory.resolve("conf"));
    Path interpreterDirectory = Files.createDirectory(temporaryDirectory.resolve("interpreter"));
    Path localRepo = Files.createDirectory(temporaryDirectory.resolve("local-repo"));
    Path logDirectory = Files.createDirectory(temporaryDirectory.resolve("logs"));
    Path pidDirectory = Files.createDirectory(temporaryDirectory.resolve("run"));
    Path credentialFile = pidDirectory.resolve("reserved-credential");
    Files.writeString(credentialFile, CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n",
        StandardCharsets.UTF_8);

    ProcessBuilder processBuilder = new ProcessBuilder(
        zeppelinHome.resolve("bin/interpreter.sh").toString(),
        "-p", "12345", "-r", ":", "-i", "group-id",
        "-d", interpreterDirectory.toString(), "-l", localRepo.toString(),
        "-g", "test");
    processBuilder.redirectErrorStream(true);
    Map<String, String> environment = processBuilder.environment();
    environment.put("JAVA_HOME", fakeJavaHome.toString());
    environment.put("ZEPPELIN_HOME", zeppelinHome.toString());
    environment.put("ZEPPELIN_CONF_DIR", confDirectory.toString());
    environment.put("ZEPPELIN_LOG_DIR", logDirectory.toString());
    environment.put("ZEPPELIN_PID_DIR", pidDirectory.toString());
    environment.put("INTERPRETER_GROUP_ID", "group-id");
    environment.put("ZEPPELIN_INTERPRETER_CREDENTIAL_FILE", credentialFile.toString());
    environment.remove("ZEPPELIN_INTERPRETER_EVENT_TOKEN");
    environment.remove("ZEPPELIN_INTERPRETER_COMMAND_TOKEN");
    environment.put("CAPTURE_FILE", captureFile.toString());
    environment.put("DOWNLOAD_CAPTURE", downloaderCapture.toString());

    Process process = processBuilder.start();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

    assertEquals(0, process.exitValue(), output);
    assertEquals("\n\n" + CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n",
        Files.readString(captureFile, StandardCharsets.UTF_8));
    assertEquals("\n\n\n", Files.readString(downloaderCapture, StandardCharsets.UTF_8));
    assertFalse(Files.exists(credentialFile));
    assertFalse(output.contains(CALLBACK_TOKEN));
    assertFalse(output.contains(COMMAND_TOKEN));
  }

  @Test
  void reservedLaunchCannotReadCredentialsOrRunDownloaderBeforeAdmission(
      @TempDir Path temporaryDirectory) throws Exception {
    Path zeppelinHome = Paths.get("..").toAbsolutePath().normalize();
    Path fakeJavaHome = Files.createDirectories(temporaryDirectory.resolve("java-home/bin"))
        .getParent();
    Path captureFile = temporaryDirectory.resolve("java-capture");
    Path fakeJava = fakeJavaHome.resolve("bin/java");
    Files.writeString(fakeJava,
        "#!/bin/bash\n"
            + "if [[ \"$1\" == \"-version\" ]]; then\n"
            + "  echo 'openjdk version \"11.0.0\"' >&2\n"
            + "  exit 0\n"
            + "fi\n"
            + "if [[ \"$*\" == *RemoteInterpreterDownloader* ]]; then\n"
            + "  printf 'downloader\\n' >> \"${CAPTURE_FILE}\"\n"
            + "  exit 0\n"
            + "fi\n"
            + "printf 'server\\n' >> \"${CAPTURE_FILE}\"\n"
            + "cat \"${ZEPPELIN_INTERPRETER_CREDENTIAL_FILE}\" >> \"${CAPTURE_FILE}\"\n",
        StandardCharsets.UTF_8);
    fakeJava.toFile().setExecutable(true);

    Path confDirectory = Files.createDirectory(temporaryDirectory.resolve("conf"));
    Path interpreterDirectory = Files.createDirectory(temporaryDirectory.resolve("interpreter"));
    Path localRepo = Files.createDirectory(temporaryDirectory.resolve("local-repo"));
    Path logDirectory = Files.createDirectory(temporaryDirectory.resolve("logs"));
    Path pidDirectory = Files.createDirectory(temporaryDirectory.resolve("run"));
    Path launchDirectory = Files.createDirectory(pidDirectory.resolve("launch"));
    Files.setPosixFilePermissions(launchDirectory,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE));
    Path credentialFile = launchDirectory.resolve("credential");
    Files.writeString(credentialFile, CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n",
        StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(credentialFile,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    Path gateFile = launchDirectory.resolve("release");
    Path processGroupFile = launchDirectory.resolve("process-group");

    ProcessBuilder processBuilder = new ProcessBuilder(
        zeppelinHome.resolve("bin/interpreter.sh").toString(),
        "-p", "12345", "-r", ":", "-i", "group-id",
        "-d", interpreterDirectory.toString(), "-l", localRepo.toString(),
        "-g", "test");
    processBuilder.redirectErrorStream(true);
    Map<String, String> environment = processBuilder.environment();
    environment.put("JAVA_HOME", fakeJavaHome.toString());
    environment.put("ZEPPELIN_HOME", zeppelinHome.toString());
    environment.put("ZEPPELIN_CONF_DIR", confDirectory.toString());
    environment.put("ZEPPELIN_LOG_DIR", logDirectory.toString());
    environment.put("ZEPPELIN_PID_DIR", pidDirectory.toString());
    environment.put("INTERPRETER_GROUP_ID", "group-id");
    environment.put("ZEPPELIN_INTERPRETER_CREDENTIAL_FILE", credentialFile.toString());
    environment.put("ZEPPELIN_INTERPRETER_LAUNCH_GATE_FILE", gateFile.toString());
    environment.put("ZEPPELIN_INTERPRETER_LAUNCH_GATE_DEADLINE_EPOCH_MILLIS",
        Long.toString(System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(30)));
    environment.put("ZEPPELIN_INTERPRETER_PROCESS_GROUP_FILE",
        processGroupFile.toString());
    environment.put("CAPTURE_FILE", captureFile.toString());
    environment.remove("ZEPPELIN_INTERPRETER_EVENT_TOKEN");
    environment.remove("ZEPPELIN_INTERPRETER_COMMAND_TOKEN");

    Process process = processBuilder.start();
    long groupRecordDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!Files.exists(processGroupFile) && process.isAlive()
        && System.nanoTime() < groupRecordDeadline) {
      Thread.sleep(10);
    }
    assertTrue(process.isAlive());
    assertTrue(Files.exists(credentialFile));
    assertTrue(Files.exists(processGroupFile));
    assertTrue(Files.readString(processGroupFile, StandardCharsets.UTF_8)
        .matches("([1-9][0-9]*):\\1\\n"));
    assertFalse(Files.exists(captureFile));

    Path pendingGate = launchDirectory.resolve("release.pending");
    Files.writeString(pendingGate, "release\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(pendingGate,
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    Files.move(pendingGate, gateFile, StandardCopyOption.ATOMIC_MOVE);

    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.exitValue(), output);
    assertEquals("downloader\nserver\n" + CALLBACK_TOKEN + "\n" + COMMAND_TOKEN + "\n",
        Files.readString(captureFile, StandardCharsets.UTF_8));
    assertFalse(Files.exists(credentialFile));
    assertFalse(Files.exists(gateFile));
    assertFalse(output.contains(CALLBACK_TOKEN));
    assertFalse(output.contains(COMMAND_TOKEN));
  }

  @Test
  void windowsSparkClusterShipsCredentialFileWithoutTokensInArguments() throws Exception {
    Path script = Paths.get("../bin/interpreter.cmd").toAbsolutePath().normalize();
    String source = Files.readString(script, StandardCharsets.UTF_8);

    assertTrue(source.contains(
        "--files \"!ZEPPELIN_LOCAL_CREDENTIAL_FILE!#zeppelin-interpreter-credential\""));
    assertTrue(source.contains(
        "set \"ZEPPELIN_INTERPRETER_CREDENTIAL_FILE=zeppelin-interpreter-credential\""));
    assertFalse(source.contains(
        "Secure interpreter credential delivery is unavailable for Windows Spark cluster mode"));
    assertTrue(source.lines()
        .filter(line -> line.contains("\"%SPARK_SUBMIT%\"")
            || line.contains("\"%ZEPPELIN_RUNNER%\""))
        .noneMatch(line -> line.contains("ZEPPELIN_INTERPRETER_EVENT_TOKEN")
            || line.contains("ZEPPELIN_INTERPRETER_COMMAND_TOKEN")));
  }

  @Test
  void unixReservedLaunchPublishesProcessGroupBeforeAdmissionGate() throws Exception {
    Path script = Paths.get("../bin/interpreter.sh").toAbsolutePath().normalize();
    String source = Files.readString(script, StandardCharsets.UTF_8);

    int processGroup = source.indexOf("establishDurableProcessGroup \"$@\"");
    int admissionGate = source.indexOf("awaitDurableLaunchAdmission", processGroup);
    assertTrue(processGroup > 0 && admissionGate > processGroup);
    assertTrue(source.contains("set -m"));
    assertTrue(source.contains("ps -o pgid= -p \"${group_leader}\""));
    assertTrue(source.contains("set -o noclobber; printf '%s:%s\\n'"));
  }
}
