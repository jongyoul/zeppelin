#!/usr/bin/env bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

set -euo pipefail

namespace="${ZEPPELIN_RBAC_NAMESPACE:-default}"
denied_namespace="${ZEPPELIN_RBAC_DENIED_NAMESPACE:-zeppelin-rbac-denied-probe}"
service_account="system:serviceaccount:default:zeppelin-server"

require_allowed() {
  local verb="$1"
  local resource="$2"
  shift 2
  if [[ "$(kubectl auth can-i --as="${service_account}" "${verb}" "${resource}" "$@")" != "yes" ]]; then
    echo "expected allow: ${verb} ${resource} $*" >&2
    exit 1
  fi
}

require_denied() {
  local verb="$1"
  local resource="$2"
  shift 2
  if [[ "$(kubectl auth can-i --as="${service_account}" "${verb}" "${resource}" "$@")" != "no" ]]; then
    echo "expected deny: ${verb} ${resource} $*" >&2
    exit 1
  fi
}

# Run only against a disposable cluster where k8s/zeppelin-server.yaml has been applied and the
# invoking identity may use Kubernetes impersonation. These are live API authorization checks,
# not a mock-client or manifest-text test.
require_allowed get namespaces
require_allowed create secrets --namespace="${namespace}"
require_allowed get secrets --namespace="${namespace}"
require_allowed delete secrets --namespace="${namespace}"
require_denied list secrets --namespace="${namespace}"
require_denied watch secrets --namespace="${namespace}"
require_denied update secrets --namespace="${namespace}"
require_denied get secrets --namespace="${denied_namespace}"

echo "Zeppelin server RBAC authorization checks passed"
