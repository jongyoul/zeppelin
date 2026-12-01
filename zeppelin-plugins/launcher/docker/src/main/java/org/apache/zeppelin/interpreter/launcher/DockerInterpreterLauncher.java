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

import com.spotify.docker.client.DockerClient;
import com.spotify.docker.client.exceptions.ContainerNotFoundException;
import com.spotify.docker.client.exceptions.DockerException;
import com.spotify.docker.client.messages.ContainerInfo;
import org.apache.commons.lang3.StringUtils;
import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.recovery.RecoveryStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Interpreter Launcher which use shell script to launch the interpreter process.
 */
public class DockerInterpreterLauncher extends InterpreterLauncher {
  private static final Logger LOGGER = LoggerFactory.getLogger(DockerInterpreterLauncher.class);

  private InterpreterLaunchContext context;
  private final DockerClientTransport transport;

  public DockerInterpreterLauncher(ZeppelinConfiguration zConf, RecoveryStorage recoveryStorage)
      throws IOException {
    super(zConf, recoveryStorage);
    // The launcher is constructed before callback and command credentials are issued. Load and
    // validate the authenticated provider transport now so plaintext endpoints fail first.
    this.transport = DockerClientTransport.from(zConf);
  }

  @Override
  public InterpreterClient launchDirectly(InterpreterLaunchContext context) throws IOException {
    LOGGER.info("Launching Interpreter: {}", context.getInterpreterSettingGroup());
    this.context = context;
    int connectTimeout = getConnectTimeout(context);
    if (connectTimeout < 200000) {
      // DockerInterpreterLauncher needs to pull the image and create the container,
      // it takes a long time, so the force is set to 200 seconds.
      LOGGER.warn("DockerInterpreterLauncher needs to pull the image and create the container, " +
          "it takes a long time, If the creation of the interpreter on docker fails, " +
          "please increase the value of `zeppelin.interpreter.connect.timeout` " +
          "in `zeppelin-site.xml`, recommend 200 seconds.");
    }

    StandardInterpreterLauncher interpreterLauncher = null;
    if (isSpark()) {
      interpreterLauncher = new SparkInterpreterLauncher(zConf, recoveryStorage);
    } else if (isFlink()) {
      interpreterLauncher = new FlinkInterpreterLauncher(zConf, recoveryStorage);
    } else {
      interpreterLauncher = new StandardInterpreterLauncher(zConf, recoveryStorage);
    }
    Map<String, String> env = interpreterLauncher.buildEnvFromProperties(context);

    return new DockerInterpreterProcess(
        zConf,
        zConf.getDockerContainerImage(),
        context.getInterpreterGroupId(),
        context.getInterpreterSettingGroup(),
        context.getInterpreterSettingName(),
        context.getProperties(),
        env,
        context.getIntpEventServerHost(),
        context.getIntpEventServerPort(),
        connectTimeout, 10, transport);
  }

  boolean isSpark() {
    return "spark".equalsIgnoreCase(context.getInterpreterSettingName());
  }

  boolean isFlink() {
    return "flink".equalsIgnoreCase(context.getInterpreterSettingName());
  }

  @Override
  public void retireRecoveredProcess(InterpreterProcessLaunchIdentity identity,
                                     long deadlineNanos) throws IOException {
    if (!InterpreterProcessLaunchIdentity.DOCKER_CONTAINER.equals(identity.getProvider())
        || !InterpreterProcessLaunchIdentity.isValidLocator(
            identity.getProvider(), identity.getLocator())) {
      super.retireRecoveredProcess(identity, deadlineNanos);
      return;
    }
    String containerId = identity.getLocator().startsWith("docker:")
        ? identity.getLocator().substring("docker:".length()) : null;
    DockerClient client = createDockerClient(deadlineNanos);
    try {
      requireProviderAuthority(identity, ProviderOperationDeadline.callCleanup(
          deadlineNanos, "Docker provider authority attestation",
          () -> providerAuthority(client, transport)));
      if (containerId == null) {
        // A caller-chosen name and labels are not provider ownership proof. A timed-out create
        // without its returned container ID remains UNKNOWN and blocks replacement after restart.
        throw new IOException(
            "Docker container creation outcome is unknown without a provider-assigned ID");
      }
      final String retirementContainerId = containerId;
      IOException lastFailure = null;
      while (System.nanoTime() < deadlineNanos) {
        try {
          ContainerInfo info = ProviderOperationDeadline.callCleanup(
              deadlineNanos, "Docker container inspection",
              () -> client.inspectContainer(retirementContainerId));
          if (!retirementContainerId.equals(info.id())) {
            throw new IOException("Docker interpreter identity was replaced");
          }
        } catch (IOException e) {
          if (causedByContainerNotFound(e)) {
            return;
          }
          lastFailure = e;
        }
        try {
          ProviderOperationDeadline.runCleanup(deadlineNanos, "Docker container kill", () -> {
            client.killContainer(retirementContainerId);
            return null;
          });
        } catch (IOException e) {
          if (causedByContainerNotFound(e)) {
            return;
          }
          lastFailure = e;
        }
        try {
          ProviderOperationDeadline.runCleanup(deadlineNanos, "Docker container removal", () -> {
            client.removeContainer(retirementContainerId);
            return null;
          });
        } catch (IOException e) {
          if (causedByContainerNotFound(e)) {
            return;
          }
          lastFailure = e;
        }
        try {
          Thread.sleep(Math.min(250, Math.max(1, TimeUnit.NANOSECONDS.toMillis(
              deadlineNanos - System.nanoTime()))));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("Interrupted while retiring Docker interpreter", e);
        }
      }
      throw lastFailure == null
          ? new IOException("Docker interpreter did not terminate before deadline")
          : lastFailure;
    } finally {
      client.close();
    }
  }

  DockerClient createDockerClient() {
    return transport.createClient();
  }

  DockerClient createDockerClient(long deadlineNanos) throws IOException {
    int timeoutMillis = ProviderOperationDeadline.remainingMillis(deadlineNanos);
    return transport.createClient(timeoutMillis);
  }

  private static boolean causedByContainerNotFound(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof ContainerNotFoundException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  static String providerAuthority(DockerClient client, ZeppelinConfiguration configuration)
      throws IOException {
    return providerAuthority(client, DockerClientTransport.from(configuration));
  }

  static String providerAuthority(DockerClient client, DockerClientTransport transport)
      throws IOException {
    String hostComponent = transport.providerAuthorityComponent();
    String daemonId;
    try {
      daemonId = client.info().id();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while attesting Docker provider authority", e);
    } catch (DockerException e) {
      throw new IOException("Unable to attest Docker provider authority", e);
    }
    if (StringUtils.isBlank(daemonId)) {
      throw new IOException("Docker daemon identity is unavailable");
    }
    return InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.DOCKER_CONTAINER, hostComponent, daemonId);
  }
}
