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
package org.apache.zeppelin.resource;

/**
 * Shares the interpreter process's local resources while routing remote lookups through the
 * credential of the current execution.
 */
public final class ExecutionScopedResourcePool implements ResourcePool {
  private final ResourcePool local;
  private final ResourcePoolConnector connector;

  public ExecutionScopedResourcePool(ResourcePool local, ResourcePoolConnector connector) {
    this.local = local;
    this.connector = connector;
  }

  @Override
  public String id() {
    return local.id();
  }

  @Override
  public Resource get(String name) {
    Resource resource = local.get(name);
    if (resource != null) {
      return resource;
    }
    ResourceSet resources = connector.getAllResources().filterByName(name);
    return resources.isEmpty() ? null : resources.get(0);
  }

  @Override
  public Resource get(String noteId, String paragraphId, String name) {
    Resource resource = local.get(noteId, paragraphId, name);
    if (resource != null) {
      return resource;
    }
    ResourceSet resources = connector.getAllResources()
        .filterByNoteId(noteId).filterByParagraphId(paragraphId).filterByName(name);
    return resources.isEmpty() ? null : resources.get(0);
  }

  @Override
  public ResourceSet getAll() {
    ResourceSet resources = local.getAll();
    resources.addAll(connector.getAllResources());
    return resources;
  }

  @Override
  public void put(String name, Object object) {
    local.put(name, object);
  }

  @Override
  public void put(String noteId, String paragraphId, String name, Object object) {
    local.put(noteId, paragraphId, name, object);
  }

  @Override
  public Resource remove(String name) {
    return local.remove(name);
  }

  @Override
  public Resource remove(String noteId, String paragraphId, String name) {
    return local.remove(noteId, paragraphId, name);
  }
}
