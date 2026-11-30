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

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.commons.lang3.StringUtils;
import org.apache.hadoop.yarn.conf.YarnConfiguration;

/** Builds the setting-specific YARN configuration and its non-secret authority fingerprint. */
final class YarnInterpreterProviderAuthority {
  private static final String RM_CLUSTER_ID = "yarn.resourcemanager.cluster-id";

  private YarnInterpreterProviderAuthority() {
  }

  static YarnConfiguration configuration(Properties properties) throws IOException {
    YarnConfiguration configuration = new YarnConfiguration();
    String configuredDirectory = properties == null
        ? null : properties.getProperty("HADOOP_CONF_DIR");
    if (StringUtils.isNotBlank(configuredDirectory)) {
      File directory = new File(configuredDirectory).getCanonicalFile();
      if (!directory.isDirectory()) {
        throw new IOException("HADOOP_CONF_DIR is not an accessible directory");
      }
      addRequiredResource(configuration, new File(directory, "core-site.xml"));
      addRequiredResource(configuration, new File(directory, "yarn-site.xml"));
    }
    if (StringUtils.isBlank(configuration.getTrimmed(RM_CLUSTER_ID))) {
      throw new IOException(
          "YARN secure launch requires an explicit ResourceManager cluster id");
    }
    return configuration;
  }

  private static void addRequiredResource(YarnConfiguration configuration, File resource)
      throws IOException {
    if (!resource.isFile()) {
      throw new IOException("Required Hadoop provider configuration is unavailable");
    }
    configuration.addResource(resource.toURI().toURL());
  }

  static String authority(YarnConfiguration configuration) throws IOException {
    if (configuration == null || StringUtils.isBlank(configuration.getTrimmed(RM_CLUSTER_ID))) {
      throw new IOException("YARN provider authority is unavailable");
    }
    List<String> effectiveConfiguration = new ArrayList<>();
    for (Map.Entry<String, String> entry : configuration) {
      effectiveConfiguration.add(entry.getKey() + "=" + entry.getValue());
    }
    Collections.sort(effectiveConfiguration);
    return InterpreterProcessLaunchIdentity.providerAuthority(
        InterpreterProcessLaunchIdentity.YARN_APPLICATION,
        effectiveConfiguration.toArray(new String[0]));
  }
}
