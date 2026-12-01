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

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Maps;
import com.google.common.io.Resources;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.spotify.docker.client.DockerClient;
import com.spotify.docker.client.LogStream;
import com.spotify.docker.client.ProgressHandler;
import com.spotify.docker.client.exceptions.ContainerNotFoundException;
import com.spotify.docker.client.exceptions.DockerException;
import com.spotify.docker.client.messages.ContainerConfig;
import com.spotify.docker.client.messages.ContainerCreation;
import com.spotify.docker.client.messages.ContainerInfo;
import com.spotify.docker.client.messages.ContainerState;
import com.spotify.docker.client.messages.ExecCreation;
import com.spotify.docker.client.messages.HostConfig;
import com.spotify.docker.client.messages.PortBinding;
import com.spotify.docker.client.messages.ProgressMessage;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.FileFilterUtils;
import org.apache.commons.lang.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars;
import org.apache.zeppelin.interpreter.launcher.utils.TarFileEntry;
import org.apache.zeppelin.interpreter.launcher.utils.TarUtils;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterProcess;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.apache.zeppelin.conf.ZeppelinConfiguration.ConfVars.ZEPPELIN_SERVER_KERBEROS_KEYTAB;

public class DockerInterpreterProcess extends RemoteInterpreterProcess {
  private static final Logger LOGGER = LoggerFactory.getLogger(DockerInterpreterProcess.class);

  private String dockerIntpServicePort = "0";

  private final String interpreterGroupId;
  private final String interpreterGroupName;
  private final String interpreterSettingName;
  private final String containerImage;
  private final Properties properties;
  private final Map<String, String> envs;
  private String callbackToken;
  private String commandToken;

  private AtomicBoolean dockerStarted = new AtomicBoolean(false);

  @VisibleForTesting
  DockerClient docker;
  private final String containerName;
  private volatile String containerId;
  private volatile boolean containerCreationSubmitted;
  private volatile ProviderOperationDeadline.PendingOperationException pendingContainerCreation;
  private String containerHost = "";
  private int containerPort = 0;
  private static final String DOCKER_INTP_JINJA = "/jinja_templates/docker-interpreter.jinja";
  static final String INCARNATION_LABEL = "zeppelin.apache.org/interpreter-incarnation";
  static final String GROUP_LABEL = "zeppelin.apache.org/interpreter-group";

  // Upload local zeppelin library to container, There are several benefits
  // Avoid the difference between the zeppelin version and the local in the container
  // 1. RemoteInterpreterServer::main(String[] args), Different versions of args may be different
  // 2. bin/interpreter.sh Start command args may be different
  // 3. In the debugging phase for easy updating, Upload the local library file to container
  @VisibleForTesting
  boolean uploadLocalLibToContainter = true;

  private ZeppelinConfiguration zConf;

  private String zeppelinHome;
  private final String containerZeppelinHome;

  @VisibleForTesting
  final String containerSparkHome;

  @VisibleForTesting
  final String dockerHost;
  private DockerClientTransport transport;

  private static final String CONTAINER_UPLOAD_TAR_DIR = "/tmp/zeppelin-tar";

  public DockerInterpreterProcess(
      ZeppelinConfiguration zConf,
      String containerImage,
      String interpreterGroupId,
      String interpreterGroupName,
      String interpreterSettingName,
      Properties properties,
      Map<String, String> envs,
      String intpEventServerHost,
      int intpEventServerPort,
      int connectTimeout,
      int connectionPoolSize
  ) {
    this(zConf, containerImage, interpreterGroupId, interpreterGroupName,
        interpreterSettingName, properties, envs, intpEventServerHost,
        intpEventServerPort, connectTimeout, connectionPoolSize, null);
  }

  DockerInterpreterProcess(
      ZeppelinConfiguration zConf,
      String containerImage,
      String interpreterGroupId,
      String interpreterGroupName,
      String interpreterSettingName,
      Properties properties,
      Map<String, String> envs,
      String intpEventServerHost,
      int intpEventServerPort,
      int connectTimeout,
      int connectionPoolSize,
      DockerClientTransport transport
  ) {
    super(connectTimeout, connectionPoolSize, intpEventServerHost, intpEventServerPort);

    this.containerImage = containerImage;
    this.interpreterGroupId = interpreterGroupId;
    this.interpreterGroupName = interpreterGroupName;
    this.interpreterSettingName = interpreterSettingName;
    this.properties = properties;
    this.envs = new HashMap<>(envs);
    this.callbackToken = this.envs.remove(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV);
    this.commandToken = this.envs.remove(InterpreterRpcSasl.COMMAND_TOKEN_ENV);

    this.zConf = zConf;
    this.transport = transport;
    this.containerName = containerName(interpreterGroupId, getIncarnationId());

    containerZeppelinHome = zConf.getString(ConfVars.ZEPPELIN_DOCKER_CONTAINER_HOME);
    containerSparkHome = zConf.getString(ConfVars.ZEPPELIN_DOCKER_CONTAINER_SPARK_HOME);
    uploadLocalLibToContainter = zConf.getBoolean(
        ConfVars.ZEPPELIN_DOCKER_UPLOAD_LOCAL_LIB_TO_CONTAINTER);

    try {
      this.zeppelinHome = getZeppelinHome();
    } catch (IOException e) {
      LOGGER.error(e.getMessage(), e);
    }
    dockerHost = zConf.getString(ConfVars.ZEPPELIN_DOCKER_HOST);
  }

  @Override
  public String getInterpreterGroupId() {
    return interpreterGroupId;
  }

  @Override
  public String getInterpreterSettingName() {
    return interpreterSettingName;
  }

  // allows a mock DockerClient to be injected in unit tests.
  @VisibleForTesting
  DockerClient createDockerClient(String dockerHost) throws IOException {
    return requireDockerTransport().createClient();
  }

  @VisibleForTesting
  DockerClient createDockerClient(String dockerHost, long deadlineNanos) throws IOException {
    int timeoutMillis = ProviderOperationDeadline.remainingMillis(deadlineNanos);
    return requireDockerTransport().createClient(timeoutMillis);
  }

  private synchronized DockerClientTransport requireDockerTransport() throws IOException {
    if (transport == null) {
      transport = DockerClientTransport.from(zConf);
    }
    return transport;
  }

  @Override
  public void start(String userName) throws IOException {
    // Public constructor compatibility permits direct construction. Revalidate before inspecting
    // credentials or performing any provider operation so this path cannot bypass the launcher
    // preflight.
    requireDockerTransport();
    if (callbackToken == null || !callbackToken.matches("[A-Za-z0-9_-]{43}")
        || commandToken == null || !commandToken.matches("[A-Za-z0-9_-]{43}")) {
      throw new IOException("Docker interpreter bootstrap credentials are unavailable");
    }
    long launchDeadlineNanos = deadlineAfterMillis(getConnectTimeout());
    long nowNanos = System.nanoTime();
    long remainingNanos = Math.max(1, launchDeadlineNanos - nowNanos);
    long retirementReserveNanos = Math.min(
        TimeUnit.MILLISECONDS.toNanos(500), Math.max(1, remainingNanos / 4));
    long launchAdmissionDeadlineNanos = Math.max(
        nowNanos + 1, launchDeadlineNanos - retirementReserveNanos);
    docker = createDockerClient(dockerHost, launchAdmissionDeadlineNanos);
    String observedProviderAuthority = ProviderOperationDeadline.call(
        launchAdmissionDeadlineNanos, "Docker provider authority attestation",
        () -> DockerInterpreterLauncher.providerAuthority(docker, requireDockerTransport()));
    // Persist a durable blocker before Docker can create anything. In-process reconciliation may
    // later replace it with Docker's returned ID; after restart it never authorizes name deletion.
    setProviderAuthority(observedProviderAuthority);
    admitProviderIdentity();

    final Map<String, List<PortBinding>> portBindings = new HashMap<>();

    // Bind container ports to host ports
    int intpServicePort = RemoteInterpreterUtils.findRandomAvailablePortOnAllLocalInterfaces();
    this.dockerIntpServicePort = String.valueOf(intpServicePort);
    final String[] ports = {dockerIntpServicePort};
    for (String port : ports) {
      List<PortBinding> hostPorts = new ArrayList<>();
      hostPorts.add(PortBinding.of("0.0.0.0", port));
      portBindings.put(port, hostPorts);
    }

    final HostConfig hostConfig = HostConfig.builder()
        .networkMode("host").portBindings(portBindings).build();

    DockerSpecTemplate specTemplate = new DockerSpecTemplate();
    specTemplate.loadProperties(getTemplateBindings());
    URL urlTemplate = this.getClass().getResource(DOCKER_INTP_JINJA);
    String template = Resources.toString(urlTemplate, StandardCharsets.UTF_8);
    String dockerCommand = specTemplate.render(template);
    int firstLineIsNewline = dockerCommand.indexOf("\n");
    if (firstLineIsNewline == 0) {
      dockerCommand = dockerCommand.replaceFirst("\n", "");
    }
    LOGGER.info("dockerCommand = {}", dockerCommand);

    List<String> listEnv = getListEnvs();
    LOGGER.info("docker environment variables = {}", envs.keySet());

    // check if the interpreter process exit script
    // if interpreter process exit, then container need exit
    StringBuilder sbStartCmd = new StringBuilder();
    sbStartCmd.append("sleep 20; ");
    sbStartCmd.append("process=RemoteInterpreterServer; ");
    sbStartCmd.append("RUNNING_PIDS=$(ps x | grep $process | grep -v grep | awk '{print $1}'); ");
    sbStartCmd.append("while [ ! -z \"$RUNNING_PIDS\" ]; ");
    sbStartCmd.append("do sleep 1; ");
    sbStartCmd.append("RUNNING_PIDS=$(ps x | grep $process | grep -v grep | awk '{print $1}'); ");
    sbStartCmd.append("done");

    // Create container with exposed ports
    final ContainerConfig containerConfig = ContainerConfig.builder()
        .hostConfig(hostConfig)
        .hostname(this.intpEventServerHost)
        .image(containerImage)
        .workingDir("/")
        .env(listEnv)
        .labels(Map.of(
            INCARNATION_LABEL, getIncarnationId(),
            GROUP_LABEL, interpreterGroupId))
        .cmd("sh", "-c", sbStartCmd.toString())
        .build();

    try {
      LOGGER.info("wait docker pull image {} ...", containerImage);
      ProviderOperationDeadline.run(launchAdmissionDeadlineNanos, "Docker image pull", () -> {
        docker.pull(containerImage, new ProgressHandler() {
          @Override
          public void progress(ProgressMessage message) throws DockerException {
            if (null != message.error()) {
              LOGGER.error(message.toString());
            }
          }
        });
        return null;
      });
    } catch (ProviderOperationDeadline.CapacityExhaustedException e) {
      // Image-pull submission was rejected before it began, and container creation has not been
      // submitted. The provisional name blocker can therefore be retired without provider I/O.
      markProviderIdentityTerminal();
      callbackToken = null;
      commandToken = null;
      notifyTermination();
      throw e;
    } catch (IOException e) {
      throw e;
    }

    // Create, start and prepare the container. If anything fails after the
    // container has been created/started, roll it back so we don't leak an
    // orphaned container holding resources until the next launch reuses the name.
    try {
      containerCreationSubmitted = true;
      final ContainerCreation containerCreation = ProviderOperationDeadline.call(
          launchAdmissionDeadlineNanos, "Docker container creation",
          () -> docker.createContainer(containerConfig, containerName));
      containerId = containerCreation.id();
      // Replace the provisional name handle with the immutable provider-assigned container ID.
      admitProviderIdentity();

      // Start container
      ProviderOperationDeadline.run(
          launchAdmissionDeadlineNanos, "Docker container start", () -> {
            docker.startContainer(containerId);
            return null;
          });

      ProviderOperationDeadline.run(
          launchAdmissionDeadlineNanos, "Docker bootstrap file copy", () -> {
            copyRunFileToContainer(containerId);
            return null;
          });

      String credentialPath = ProviderOperationDeadline.call(
          launchAdmissionDeadlineNanos, "Docker bootstrap credential copy",
          () -> copyBootstrapCredentialToContainer(containerId));
      ProviderOperationDeadline.run(
          launchAdmissionDeadlineNanos, "Docker interpreter bootstrap execution", () -> {
            execInContainer(containerId,
                InterpreterRpcSasl.BOOTSTRAP_CREDENTIAL_FILE_ENV + "=" + credentialPath
                    + " " + dockerCommand,
                false);
            return null;
          });
    } catch (ProviderOperationDeadline.CapacityExhaustedException e) {
      // The executor rejected createContainer before the provider call began. Restore the
      // pre-submission state so cleanup can prove that no container needs reconciliation.
      boolean terminal;
      if (StringUtils.isBlank(containerId)) {
        containerCreationSubmitted = false;
        markProviderIdentityTerminal();
        terminal = true;
      } else {
        terminal = cleanupContainerQuietly(launchDeadlineNanos);
      }
      publishLaunchCleanup(terminal);
      throw e;
    } catch (ProviderOperationDeadline.PendingOperationException e) {
      if (StringUtils.isBlank(containerId)) {
        pendingContainerCreation = e;
      }
      publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
      throw e;
    } catch (IOException e) {
      publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
      throw e;
    } catch (RuntimeException e) {
      publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
      throw e;
    }

    // wait until interpreter send dockerStarted message through thrift rpc
    synchronized (dockerStarted) {
      LOGGER.info("Waiting for interpreter container to be ready");
      while (!dockerStarted.get() && !Thread.currentThread().isInterrupted()) {
        long admissionRemainingNanos = launchAdmissionDeadlineNanos - System.nanoTime();
        if (admissionRemainingNanos <= 0) {
          LOGGER.info("Interpreter docker creation is time out in {} seconds",
              getConnectTimeout() / 1000);
          publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
          throw new IOException(
              "Launching zeppelin interpreter on docker is time out, kill it now");
        }
        try {
          long waitMillis = TimeUnit.NANOSECONDS.toMillis(admissionRemainingNanos);
          int waitNanos = (int) (admissionRemainingNanos
              - TimeUnit.MILLISECONDS.toNanos(waitMillis));
          dockerStarted.wait(waitMillis, waitNanos);
        } catch (InterruptedException e) {
          // Restore interrupted state...
          Thread.currentThread().interrupt();
          publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
          throw new IOException("Remote interpreter is not accessible", e);
        }
      }
    }

    // waits for interpreter thrift rpc server ready
    boolean endpointReady = false;
    while (System.nanoTime() < launchAdmissionDeadlineNanos) {
      if (RemoteInterpreterUtils.checkIfRemoteEndpointAccessible(getHost(), getPort())) {
        endpointReady = true;
        break;
      } else {
        try {
          long remainingMillis = Math.max(1, TimeUnit.NANOSECONDS.toMillis(
              launchAdmissionDeadlineNanos - System.nanoTime()));
          Thread.sleep(Math.min(1_000, remainingMillis));
        } catch (InterruptedException e) {
          LOGGER.error(e.getMessage(), e);
          // Restore interrupted state...
          Thread.currentThread().interrupt();
          publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
          throw new IOException("Interrupted while verifying Docker interpreter endpoint", e);
        }
      }
    }
    if (!endpointReady) {
      publishLaunchCleanup(cleanupContainerQuietly(launchDeadlineNanos));
      throw new IOException("Docker interpreter endpoint was not ready before deadline");
    }
  }

  private String copyBootstrapCredentialToContainer(String targetContainerId)
      throws IOException, DockerException, InterruptedException {
    Path temporaryDirectory = org.apache.zeppelin.util.FileUtils.createOwnerOnlyTempDirectory(
        Path.of(System.getProperty("java.io.tmpdir")), "zeppelin-docker-credential-");
    Path credentialFile = temporaryDirectory.resolve(
        "zeppelin-interpreter-credential-" + getIncarnationId());
    try {
      org.apache.zeppelin.util.FileUtils.atomicWriteToFile(
          callbackToken + "\n" + commandToken + "\n", credentialFile.toFile(),
          EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      docker.copyToContainer(credentialFile, targetContainerId, "/tmp");
      String containerCredentialPath = "/tmp/" + credentialFile.getFileName();
      execInContainer(targetContainerId,
          "chmod 600 -- " + containerCredentialPath, true);
      callbackToken = null;
      commandToken = null;
      return containerCredentialPath;
    } finally {
      Files.deleteIfExists(credentialFile);
      Files.deleteIfExists(temporaryDirectory);
    }
  }

  @Override
  public void processStarted(int port, String host) {
    containerHost = host;
    containerPort = port;
    LOGGER.info("Interpreter container created {}:{}", containerHost, containerPort);
    synchronized (dockerStarted) {
      dockerStarted.set(true);
      dockerStarted.notifyAll();
    }
  }

  @VisibleForTesting
  Properties getTemplateBindings() {
    Properties dockerProperties = new Properties();

    // docker template properties
    dockerProperties.put("CONTAINER_ZEPPELIN_HOME", containerZeppelinHome);
    dockerProperties.put("zeppelin.interpreter.container.image", containerImage);
    dockerProperties.put("zeppelin.interpreter.group.id", interpreterGroupId);
    dockerProperties.put("zeppelin.interpreter.group.name", interpreterGroupName);
    dockerProperties.put("zeppelin.interpreter.setting.name", interpreterSettingName);
    dockerProperties.put("zeppelin.interpreter.localRepo", "/tmp/local-repo");
    dockerProperties.put("zeppelin.interpreter.rpc.portRange",
        dockerIntpServicePort + ":" + dockerIntpServicePort);
    dockerProperties.put("zeppelin.server.rpc.host", intpEventServerHost);
    dockerProperties.put("zeppelin.server.rpc.portRange", intpEventServerPort);

    // interpreter properties overrides the values
    dockerProperties.putAll(Maps.fromProperties(properties));

    return dockerProperties;
  }

  @VisibleForTesting
  List<String> getListEnvs() {
    // environment variables
    envs.put("ZEPPELIN_HOME", containerZeppelinHome);
    envs.put("ZEPPELIN_CONF_DIR", containerZeppelinHome + "/conf");
    envs.put("ZEPPELIN_FORCE_STOP", "true");
    envs.put("SPARK_HOME", this.containerSparkHome);

    // remove JAVA_HOME from envs to avoid misconfiguration in container
    envs.remove("JAVA_HOME");

    // remove PATH from envs to avoid misconfiguration in container
    envs.remove("PATH");

    // set container time zone
    envs.put("TZ", zConf.getString(ConfVars.ZEPPELIN_DOCKER_TIME_ZONE));

    List<String> listEnv = new ArrayList<>();
    for (Map.Entry<String, String> entry : this.envs.entrySet()) {
      String env = entry.getKey() + "=" + entry.getValue();
      listEnv.add(env);
    }
    return listEnv;
  }

  @Override
  public void stop() {
    boolean terminal = false;
    long retirementDeadlineNanos = deadlineAfterMillis(getConnectTimeout());
    try {
      if (isRunning()) {
        LOGGER.info("Kill interpreter process");
        try {
          callRemoteFunction(client -> {
            client.shutdown();
            return null;
          });
        } catch (Exception e) {
          LOGGER.warn("Ignore the exception when shutting down", e);
        }
      }
      try {
        retireExactContainer(retirementDeadlineNanos, "Docker interpreter");
        terminal = true;
      } catch (IOException e) {
        LOGGER.error(e.getMessage(), e);
      } finally {
        if (terminal) {
          docker.close();
        }
      }
    } finally {
      callbackToken = null;
      commandToken = null;
      if (terminal) {
        markProviderIdentityTerminal();
        notifyTermination();
      } else {
        notifyRetirementPending();
      }
    }
    if (!terminal) {
      throw new IllegalStateException(
          "Docker interpreter remains pending durable retirement");
    }
  }

  private static long deadlineAfterMillis(long timeoutMillis) {
    long now = System.nanoTime();
    long deadline = now + TimeUnit.MILLISECONDS.toNanos(Math.max(1, timeoutMillis));
    return deadline < now ? Long.MAX_VALUE : deadline;
  }

  private static String containerName(String groupId, String incarnationId) {
    String safeGroup = groupId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "-");
    safeGroup = safeGroup.replaceFirst("^[^a-z0-9]+", "");
    if (safeGroup.isEmpty()) {
      safeGroup = "zeppelin";
    }
    int maximumGroupLength = Math.max(1, 128 - incarnationId.length() - 1);
    if (safeGroup.length() > maximumGroupLength) {
      safeGroup = safeGroup.substring(0, maximumGroupLength);
    }
    return safeGroup + "-" + incarnationId.toLowerCase(Locale.ROOT);
  }

  // Best-effort removal of a container that was (partially) created during start().
  private boolean cleanupContainerQuietly(long deadlineNanos) {
    boolean terminal = false;
    try {
      retireExactContainer(deadlineNanos, "Failed Docker launch");
      terminal = true;
    } catch (IOException e) {
      LOGGER.warn("Failed to reconcile container {} during cleanup", containerName, e);
    }
    if (terminal) {
      markProviderIdentityTerminal();
    }
    return terminal;
  }

  private void publishLaunchCleanup(boolean terminal) {
    callbackToken = null;
    commandToken = null;
    if (terminal) {
      notifyTermination();
    } else {
      notifyRetirementPending();
    }
  }

  private void retireExactContainer(long deadlineNanos, String description) throws IOException {
    String retirementTarget = ProviderOperationDeadline.callCleanup(
        deadlineNanos, description + " ownership inspection", this::resolveOwnedContainerTarget);
    if (retirementTarget == null) {
      return;
    }
    IOException killFailure = null;
    try {
      ProviderOperationDeadline.callCleanup(deadlineNanos, description + " kill", () -> {
        try {
          docker.killContainer(retirementTarget);
          return true;
        } catch (ContainerNotFoundException e) {
          return false;
        }
      });
    } catch (IOException e) {
      killFailure = e;
    }
    try {
      ProviderOperationDeadline.callCleanup(deadlineNanos, description + " removal", () -> {
        try {
          docker.removeContainer(retirementTarget);
          return true;
        } catch (ContainerNotFoundException e) {
          return false;
        }
      });
    } catch (IOException removalFailure) {
      if (killFailure != null) {
        removalFailure.addSuppressed(killFailure);
      }
      throw removalFailure;
    }
  }

  private String resolveOwnedContainerTarget()
      throws DockerException, InterruptedException, IOException {
    reconcilePendingContainerCreation();
    if (StringUtils.isBlank(containerId)) {
      if (containerCreationSubmitted) {
        throw new IOException(
            "Docker container creation outcome is unknown without a provider-assigned ID");
      }
      return null;
    }
    ContainerInfo info;
    try {
      info = docker.inspectContainer(containerId);
    } catch (ContainerNotFoundException e) {
      return null;
    }
    if (!containerId.equals(info.id()) || !isOwnedContainer(info)) {
      throw new IOException("Refusing to retire a Docker container without exact ownership");
    }
    return info.id();
  }

  private void reconcilePendingContainerCreation() throws IOException {
    ProviderOperationDeadline.PendingOperationException pending = pendingContainerCreation;
    if (pending == null || !StringUtils.isBlank(containerId)) {
      return;
    }
    if (!pending.isComplete()) {
      throw new IOException("Docker container creation remains pending");
    }
    Object result = pending.completedResult();
    if (!(result instanceof ContainerCreation)
        || StringUtils.isBlank(((ContainerCreation) result).id())) {
      throw new IOException("Docker container creation completed without an exact provider ID");
    }
    containerId = ((ContainerCreation) result).id();
    pendingContainerCreation = null;
    // Persist the provider-assigned ID before any exact-ID retirement attempt. A failed durable
    // replacement leaves the provisional admission intact and replacement launch blocked.
    admitProviderIdentity();
  }

  private boolean isOwnedContainer(ContainerInfo info) {
    Map<String, String> labels = info == null || info.config() == null
        ? null : info.config().labels();
    return labels != null
        && getIncarnationId().equals(labels.get(INCARNATION_LABEL))
        && interpreterGroupId.equals(labels.get(GROUP_LABEL));
  }

  @Override
  public String getHost() {
    return containerHost;
  }

  @Override
  public int getPort() {
    return containerPort;
  }

  @Override
  public boolean isAlive() {
    DockerClient client = docker;
    if (client == null || StringUtils.isBlank(containerId)) {
      return false;
    }
    try {
      ContainerInfo info = client.inspectContainer(containerId);
      if (!isOwnedContainer(info)) {
        return false;
      }
      ContainerState state = info.state();
      boolean alive = Boolean.TRUE.equals(state.running()) || Boolean.TRUE.equals(state.paused());
      if (!alive && dockerStarted.get()) {
        // An exited container is still an allocated provider resource. Preserve the exact receipt
        // until bounded cleanup removes it and only that cleanup publishes terminal state.
        notifyRetirementPending();
      }
      return alive;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception e) {
      LOGGER.warn("Failed to inspect container {} for liveness", containerName, e);
      return false;
    }
  }

  @Override
  public boolean isRunning() {
    boolean running = RemoteInterpreterUtils.checkIfRemoteEndpointAccessible(getHost(), getPort());
    if (!running && dockerStarted.get() && !isAlive()) {
      notifyRetirementPending();
    }
    return running;
  }

  @Override
  public String getProviderIdentity() {
    return StringUtils.isBlank(containerId)
        ? "docker-name:" + containerName + ":" + getIncarnationId()
        : "docker:" + containerId;
  }

  @Override
  public boolean isProviderIdentityCurrent(String expectedIdentity) {
    if (expectedIdentity == null || !expectedIdentity.equals(getProviderIdentity())) {
      return false;
    }
    DockerClient client = getDockerClient();
    if (client == null) {
      return false;
    }
    try {
      if (StringUtils.isBlank(containerId)) {
        return false;
      }
      ContainerInfo info = client.inspectContainer(containerId);
      if (!isOwnedContainer(info)) {
        return false;
      }
      ContainerState state = info.state();
      return expectedIdentity.equals("docker:" + info.id())
          && (Boolean.TRUE.equals(state.running()) || Boolean.TRUE.equals(state.paused()))
          && isAuthenticatedCommandEndpointCurrent();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    } catch (DockerException e) {
      return false;
    }
  }

  @Override
  public String getErrorMessage() {
    DockerClient client = docker;
    if (client == null) {
      return null;
    }
    try {
      if (StringUtils.isBlank(containerId)) {
        return null;
      }
      ContainerState state = client.inspectContainer(containerId).state();
      return describeContainerFailure(state);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (Exception e) {
      LOGGER.warn("Failed to inspect container {} for error message", containerName, e);
      return null;
    }
  }

  // Returns null when the container is still running or exited cleanly,
  // otherwise a human-readable reason for the failure.
  private String describeContainerFailure(ContainerState state) {
    if (Boolean.TRUE.equals(state.running())) {
      return null;
    }
    if (Boolean.TRUE.equals(state.oomKilled())) {
      return "Interpreter container " + containerName
          + " was OOMKilled (exitCode=" + state.exitCode() + ")";
    }
    Long exitCode = state.exitCode();
    if (exitCode != null && exitCode != 0) {
      return "Interpreter container " + containerName + " exited with code " + exitCode;
    }
    return null;
  }

  // upload keytab and configuration file to interpreter container:
  // keytab file & zeppelin-site.xml & krb5.conf
  // NOTE: The path to the file uploaded to the container,
  // Can not be repeated, otherwise it will lead to failure.
  private void copyRunFileToContainer(String containerId)
      throws IOException, DockerException, InterruptedException {
    HashMap<String, String> copyFiles = new HashMap<>();

    // Rebuild directory
    rmInContainer(containerId, containerZeppelinHome);
    mkdirInContainer(containerId, containerZeppelinHome);


    // 1) zeppelin-site.xml is uploaded to `${CONTAINER_ZEPPELIN_HOME}` directory in the container
    String confPath = "/conf";
    String zeplConfPath = getPathByHome(zeppelinHome, confPath);
    mkdirInContainer(containerId, containerZeppelinHome);
    String containerZeplConfPath = containerZeppelinHome + confPath;
    copyFiles.put(
        zeplConfPath + "/zeppelin-site.xml", containerZeplConfPath + "/zeppelin-site.xml");
    copyFiles.put(zeplConfPath + "/log4j.properties", containerZeplConfPath + "/log4j.properties");
    copyFiles.put(zeplConfPath + "/log4j2.properties",
        containerZeplConfPath + "/log4j2.properties");
    copyFiles.put(zeplConfPath + "/log4j_yarn_cluster.properties",
        containerZeplConfPath + "/log4j_yarn_cluster.properties");

    // 2) upload krb5.conf to container
    String krb5conf = "/etc/krb5.conf";
    File krb5File = new File(krb5conf);
    if (krb5File.exists()) {
      rmInContainer(containerId, krb5conf);
      copyFiles.put(krb5conf, krb5conf);
    } else {
      LOGGER.warn("{} file not found, Did not upload the krb5.conf to the container!", krb5conf);
    }

    // TODO(Vince): Interpreter specific settings, we should consider general property or some
    // other more elegant solution
    // 3) Get the keytab file in each interpreter properties
    // Upload Keytab file to container, Keep the same directory as local host
    // 3.1) shell interpreter properties keytab file
    String intpKeytab = properties.getProperty("zeppelin.shell.keytab.location", "");
    if (StringUtils.isBlank(intpKeytab)) {
      // 3.2) spark interpreter properties keytab file
      intpKeytab = properties.getProperty("spark.yarn.keytab", "");
    }
    if (StringUtils.isBlank(intpKeytab)) {
      // 3.3) livy interpreter properties keytab file
      intpKeytab = properties.getProperty("zeppelin.livy.keytab", "");
    }
    if (StringUtils.isBlank(intpKeytab)) {
      // 3.4) jdbc interpreter properties keytab file
      intpKeytab = properties.getProperty("zeppelin.jdbc.keytab.location", "");
    }
    if (!StringUtils.isBlank(intpKeytab)) {
      LOGGER.info("intpKeytab : {}", intpKeytab);
      copyFiles.putIfAbsent(intpKeytab, intpKeytab);
    }
    // 3.5) zeppelin server keytab file
    String zeppelinServerKeytab = zConf.getString(ZEPPELIN_SERVER_KERBEROS_KEYTAB);
    if (!StringUtils.isBlank(zeppelinServerKeytab)) {
      copyFiles.putIfAbsent(zeppelinServerKeytab, zeppelinServerKeytab);
    }

    // 4) hadoop conf dir
    if (envs.containsKey("HADOOP_CONF_DIR")) {
      String hadoopConfDir = envs.get("HADOOP_CONF_DIR");
      copyFiles.put(hadoopConfDir, hadoopConfDir);
    }

    // 5) spark conf dir
    if (envs.containsKey("SPARK_CONF_DIR")) {
      String sparkConfDir = envs.get("SPARK_CONF_DIR");
      rmInContainer(containerId, containerSparkHome + "/conf");
      mkdirInContainer(containerId, containerSparkHome + "/conf");
      copyFiles.put(sparkConfDir, containerSparkHome + "/conf");
      envs.put("SPARK_CONF_DIR", containerSparkHome + "/conf");
    }

    if (uploadLocalLibToContainter){
      // 6) ${ZEPPELIN_HOME}/bin is uploaded to `${CONTAINER_ZEPPELIN_HOME}`
      //    directory in the container
      String binPath = "/bin";
      String zeplBinPath = getPathByHome(zeppelinHome, binPath);
      String containerZeplBinPath = containerZeppelinHome + binPath;
      mkdirInContainer(containerId, containerZeplBinPath);
      docker.copyToContainer(new File(zeplBinPath).toPath(), containerId, containerZeplBinPath);

      // 7) ${ZEPPELIN_HOME}/interpreter/spark is uploaded to `${CONTAINER_ZEPPELIN_HOME}`
      //    directory in the container
      String intpGrpPath = "/interpreter/" + interpreterGroupName;
      String intpGrpAllPath = getPathByHome(zeppelinHome, intpGrpPath);
      String containerIntpGrpPath = containerZeppelinHome + intpGrpPath;
      mkdirInContainer(containerId, containerIntpGrpPath);
      docker.copyToContainer(new File(intpGrpAllPath).toPath(), containerId, containerIntpGrpPath);

      // 8) ${ZEPPELIN_HOME}/lib/interpreter/zeppelin-interpreter-shaded-<version>.jar
      //    is uploaded to `${CONTAINER_ZEPPELIN_HOME}` directory in the container
      String intpPath = "/interpreter";
      String intpAllPath = getPathByHome(zeppelinHome, intpPath);
      String containerIntpAllPath = containerZeppelinHome + intpPath;
      Collection<File> listFiles = FileUtils.listFiles(new File(intpAllPath),
          FileFilterUtils.suffixFileFilter("jar"), null);
      for (File jarfile : listFiles) {
        String jarfilePath = jarfile.getAbsolutePath();
        String jarfileName = jarfile.getName();
        String containerJarfilePath = containerIntpAllPath + "/" + jarfileName;
        if (!StringUtils.isBlank(jarfilePath)) {
          copyFiles.putIfAbsent(jarfilePath, containerJarfilePath);
        }
      }
    }

    deployToContainer(containerId, copyFiles);
  }

  private void deployToContainer(String containerId, HashMap<String, String> copyFiles)
      throws InterruptedException, DockerException, IOException {
    // mkdir CONTAINER_UPLOAD_TAR_DIR
    mkdirInContainer(containerId, CONTAINER_UPLOAD_TAR_DIR);

    // file tar package
    String tarFile = file2Tar(copyFiles);

    // copy tar to ZEPPELIN_CONTAINER_DIR, auto unzip
    try (InputStream inputStream = new FileInputStream(tarFile)) {
      docker.copyToContainer(inputStream, containerId, CONTAINER_UPLOAD_TAR_DIR);
    }

    // copy all files in CONTAINER_UPLOAD_TAR_DIR to the root directory
    cpdirInContainer(containerId, CONTAINER_UPLOAD_TAR_DIR + "/*", "/");

    // delete tar file in the local
    Files.delete(Paths.get(tarFile));
  }

  private void mkdirInContainer(String containerId, String path)
      throws DockerException, InterruptedException {
    String execCommand = "mkdir " + path + " -p";
    execInContainer(containerId, execCommand, true);
  }

  private void rmInContainer(String containerId, String path)
      throws DockerException, InterruptedException {
    String execCommand = "rm " + path + " -R";
    execInContainer(containerId, execCommand, true);
  }

  private void cpdirInContainer(String containerId, String from, String to)
      throws DockerException, InterruptedException {
    String execCommand = "cp " + from + " " + to + " -R";
    execInContainer(containerId, execCommand, true);
  }

  private void execInContainer(String containerId, String execCommand, boolean logout)
      throws DockerException, InterruptedException {

    LOGGER.info("exec container commmand: {}", execCommand);

    final String[] command = {"sh", "-c", execCommand};
    final ExecCreation execCreation = docker.execCreate(
        containerId, command, DockerClient.ExecCreateParam.attachStdout(),
        DockerClient.ExecCreateParam.attachStderr());

    LogStream logStream = docker.execStart(execCreation.id());
    while (logStream.hasNext() && logout) {
      final String log = UTF_8.decode(logStream.next().content()).toString();
      LOGGER.info(log);
    }
  }

  private String file2Tar(HashMap<String, String> copyFiles) throws IOException {
    File tmpDir = Files.createTempDirectory("file2Tar").toFile();

    Date date = new Date();
    String tarFileName = tmpDir.getPath() + date.getTime() + ".tar";

    List<TarFileEntry> tarFileEntries = new ArrayList<>();
    for (Map.Entry<String, String> entry : copyFiles.entrySet()) {
      String filePath = entry.getKey();
      String archivePath = entry.getValue();
      TarFileEntry tarFileEntry = new TarFileEntry(new File(filePath), archivePath);
      tarFileEntries.add(tarFileEntry);
    }

    TarUtils.compress(tarFileName, tarFileEntries);

    return tarFileName;
  }

  @VisibleForTesting
  boolean isSpark() {
    return "spark".equalsIgnoreCase(interpreterGroupName);
  }

  private String getZeppelinHome() throws IOException {
    // check zeppelinHome is exist
    File fileZeppelinHome = new File(zConf.getZeppelinHome());
    if (fileZeppelinHome.exists() && fileZeppelinHome.isDirectory()) {
      return zConf.getZeppelinHome();
    }

    throw new IOException("Can't find zeppelin home path!");
  }

  // ${ZEPPELIN_HOME}/interpreter/${interpreter-name}
  // ${ZEPPELIN_HOME}/lib/interpreter
  private String getPathByHome(String homeDir, String path) throws IOException {
    File file = null;
    if (null == homeDir || StringUtils.isEmpty(homeDir)) {
      file = new File(path);
    } else {
      file = new File(homeDir, path);
    }
    if (file.exists()) {
      return file.getAbsolutePath();
    }

    throw new IOException("Can't find directory in " + homeDir + path + "!");
  }
}
