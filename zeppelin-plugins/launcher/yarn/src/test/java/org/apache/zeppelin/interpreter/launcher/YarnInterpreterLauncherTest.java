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

import org.apache.zeppelin.conf.ZeppelinConfiguration;
import org.apache.zeppelin.interpreter.InterpreterOption;
import org.apache.zeppelin.interpreter.remote.InterpreterRpcSasl;
import org.apache.zeppelin.interpreter.remote.RemoteInterpreterEventClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class YarnInterpreterLauncherTest {

  @Test
  void passesBootstrapCredentialsToYarnLauncherEnvironment() {
    YarnInterpreterLauncher launcher = new YarnInterpreterLauncher(
        ZeppelinConfiguration.load(), null);
    InterpreterLaunchContext context = new InterpreterLaunchContext(
        new Properties(), new InterpreterOption(), null, "user", "group-id",
        "setting-id", "group", "name", 0, "host");
    context.setIntpEventCallbackToken("callback-token");
    context.setIntpCommandToken("command-token");

    Map<String, String> environment = launcher.buildEnvFromProperties(context);

    assertEquals("callback-token",
        environment.get(RemoteInterpreterEventClient.CALLBACK_TOKEN_ENV));
    assertEquals("command-token",
        environment.get(InterpreterRpcSasl.COMMAND_TOKEN_ENV));
  }

  @Test
  void providerAuthorityIsBoundToTheOriginalSettingHadoopConfiguration() throws Exception {
    Path first = Files.createTempDirectory("yarn-provider-a");
    Path second = Files.createTempDirectory("yarn-provider-b");
    writeConfiguration(first, "cluster-a", "rm-a.example:8032");
    writeConfiguration(second, "cluster-b", "rm-b.example:8032");
    Properties firstProperties = new Properties();
    firstProperties.setProperty("HADOOP_CONF_DIR", first.toString());
    Properties secondProperties = new Properties();
    secondProperties.setProperty("HADOOP_CONF_DIR", second.toString());

    String firstAuthority = YarnInterpreterProviderAuthority.authority(
        YarnInterpreterProviderAuthority.configuration(firstProperties));
    String secondAuthority = YarnInterpreterProviderAuthority.authority(
        YarnInterpreterProviderAuthority.configuration(secondProperties));

    assertNotEquals(firstAuthority, secondAuthority);
  }

  @Test
  void providerAuthorityFailsClosedWithoutExplicitClusterIdentity() throws Exception {
    Path directory = Files.createTempDirectory("yarn-provider-unknown");
    writeConfiguration(directory, "", "rm.example:8032");
    Properties properties = new Properties();
    properties.setProperty("HADOOP_CONF_DIR", directory.toString());

    assertThrows(IOException.class,
        () -> YarnInterpreterProviderAuthority.configuration(properties));
  }

  private static void writeConfiguration(Path directory, String clusterId, String rmAddress)
      throws IOException {
    Files.writeString(directory.resolve("core-site.xml"),
        "<configuration></configuration>");
    Files.writeString(directory.resolve("yarn-site.xml"),
        "<configuration>"
            + "<property><name>yarn.resourcemanager.cluster-id</name><value>"
            + clusterId + "</value></property>"
            + "<property><name>yarn.resourcemanager.address</name><value>"
            + rmAddress + "</value></property>"
            + "</configuration>");
  }
}
