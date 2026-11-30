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

import com.google.gson.Gson;
import org.apache.zeppelin.common.JsonSerializable;
import org.apache.zeppelin.resource.ResourceId;

/**
 * message payload to invoke method of resource in the resourcepool
 */
public class InvokeResourceMethodEventMessage implements JsonSerializable {
  private static final Gson gson = new Gson();
  private static final int MAX_METHOD_NAME_LENGTH = 64;
  private static final int MAX_RESOURCE_NAME_LENGTH = 512;
  private static final int MAX_PARAMETER_STRING_LENGTH = 1024 * 1024;
  private static final int MAX_PARAMETER_STRING_TOTAL = 4 * 1024 * 1024;

  public final ResourceId resourceId;
  public final String methodName;
  public final String[] paramClassnames;
  public final Object[] params;
  public final String returnResourceName;

  public InvokeResourceMethodEventMessage(
      ResourceId resourceId,
      String methodName,
      Class[] paramtypes,
      Object[] params,
      String returnResourceName
  ) {
    this.resourceId = resourceId;
    this.methodName = methodName;
    if (paramtypes != null) {
      paramClassnames = new String[paramtypes.length];
      for (int i = 0; i < paramClassnames.length; i++) {
        paramClassnames[i] = paramtypes[i].getName();
      }
    } else {
      paramClassnames = null;
    }

    this.params = params;
    this.returnResourceName = returnResourceName;
  }

  public Class [] getParamTypes() throws ClassNotFoundException {
    if (paramClassnames == null) {
      return new Class[0];
    }
    if (paramClassnames.length > 8) {
      throw new ClassNotFoundException("Too many remote resource parameters");
    }
    Class [] types = new Class[paramClassnames.length];
    for (int i = 0; i < paramClassnames.length; i++) {
      if ("int".equals(paramClassnames[i])) {
        types[i] = int.class;
      } else if (String.class.getName().equals(paramClassnames[i])) {
        types[i] = String.class;
      } else {
        throw new ClassNotFoundException("Remote resource parameter type is not allowed");
      }
    }

    return types;
  }

  public Object[] getValidatedParams() throws ClassNotFoundException {
    Class[] types = getParamTypes();
    Object[] values = params == null ? new Object[0] : params;
    if (types.length != values.length) {
      throw new ClassNotFoundException("Remote resource parameter count does not match");
    }
    Object[] validated = new Object[values.length];
    int stringCharacters = 0;
    for (int i = 0; i < values.length; i++) {
      if (types[i] == int.class && values[i] instanceof Number) {
        Number number = (Number) values[i];
        double doubleValue = number.doubleValue();
        int intValue = number.intValue();
        if (!Double.isFinite(doubleValue) || doubleValue != intValue) {
          throw new ClassNotFoundException("Remote resource integer parameter is invalid");
        }
        validated[i] = intValue;
      } else if (types[i] == String.class && values[i] instanceof String) {
        String value = (String) values[i];
        if (value.length() > MAX_PARAMETER_STRING_LENGTH
            || stringCharacters > MAX_PARAMETER_STRING_TOTAL - value.length()) {
          throw new ClassNotFoundException("Remote resource string parameter exceeds the limit");
        }
        stringCharacters += value.length();
        validated[i] = value;
      } else {
        throw new ClassNotFoundException("Remote resource parameter value is invalid");
      }
    }
    return validated;
  }

  public void validate() throws ClassNotFoundException {
    if (resourceId == null || methodName == null || methodName.isEmpty()
        || methodName.length() > MAX_METHOD_NAME_LENGTH
        || methodName.indexOf('\n') >= 0 || methodName.indexOf('\r') >= 0
        || methodName.indexOf('\t') >= 0) {
      throw new ClassNotFoundException("Remote resource operation is invalid");
    }
    if (returnResourceName != null
        && (returnResourceName.isEmpty()
            || returnResourceName.length() > MAX_RESOURCE_NAME_LENGTH
            || returnResourceName.indexOf('\n') >= 0
            || returnResourceName.indexOf('\r') >= 0
            || returnResourceName.indexOf('\t') >= 0)) {
      throw new ClassNotFoundException("Remote return resource name is invalid");
    }
    getValidatedParams();
  }

  public boolean shouldPutResultIntoResourcePool() {
    return (returnResourceName != null);
  }

  @Override
  public int hashCode() {
    String hash = resourceId.hashCode() + methodName;
    if (paramClassnames != null) {
      for (String name : paramClassnames) {
        hash += name;
      }
    }
    if (returnResourceName != null) {
      hash += returnResourceName;
    }

    return hash.hashCode();
  }

  @Override
  public boolean equals(Object o) {
    if (o instanceof InvokeResourceMethodEventMessage) {
      InvokeResourceMethodEventMessage r = (InvokeResourceMethodEventMessage) o;
      return r.hashCode() == hashCode();
    } else {
      return false;
    }
  }

  public String toJson() {
    return gson.toJson(this);
  }

  public static InvokeResourceMethodEventMessage fromJson(String json) {
    return gson.fromJson(json, InvokeResourceMethodEventMessage.class);
  }
}
