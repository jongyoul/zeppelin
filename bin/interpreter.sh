#!/bin/bash
#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#


bin="$(dirname "${BASH_SOURCE-$0}")"
bin="$(cd "${bin}">/dev/null; pwd)"

function usage() {
    echo "usage) $0 -p <port> -r <intp_port> -d <interpreter dir to load> -l <local interpreter repo dir to load> -g <interpreter group name>"
}

function downloadInterpreterLibraries() {
    mkdir -p "${LOCAL_INTERPRETER_REPO}"
    local -a JAVA_INTP_OPTS_ARRAY=()
    local -a INTERPRETER_DOWNLOAD_COMMAND=()
    local ZEPPELIN_DOWNLOADER="org.apache.zeppelin.interpreter.remote.RemoteInterpreterDownloader"
    IFS=' ' read -r -a JAVA_INTP_OPTS_ARRAY <<< "${JAVA_INTP_OPTS}"
    INTERPRETER_DOWNLOAD_COMMAND+=("${ZEPPELIN_RUNNER}" "${JAVA_INTP_OPTS_ARRAY[@]}" "-cp" "${ZEPPELIN_INTP_CLASSPATH_OVERRIDES}:${ZEPPELIN_INTP_CLASSPATH}" "${ZEPPELIN_DOWNLOADER}" "${CALLBACK_HOST}" "${PORT}" "${INTERPRETER_SETTING_NAME}" "${LOCAL_INTERPRETER_REPO}")
    echo "Interpreter download command: ${INTERPRETER_DOWNLOAD_COMMAND[@]}"
    "${INTERPRETER_DOWNLOAD_COMMAND[@]}"
}

# pre-requisites for checking that we're running in container
if [ -f /proc/self/cgroup ] && [ -n "$(command -v getent)" ]; then
    # checks if we're running in container...
    if awk -F: '/cpu/ && $3 ~ /^\/$/{ c=1 } END { exit c }' /proc/self/cgroup; then
        # Check whether there is a passwd entry for the container UID
        myuid="$(id -u)"
        mygid="$(id -g)"
        # turn off -e for getent because it will return error code in anonymous uid case
        set +e
        uidentry="$(getent passwd "$myuid")"
        set -e

        # If there is no passwd entry for the container UID, attempt to create one
        if [ -z "$uidentry" ] ; then
            if [ -w /etc/passwd ] ; then
                echo "zeppelin:x:$myuid:$mygid:anonymous uid:$ZEPPELIN_HOME:/bin/false" >> /etc/passwd
            else
                echo "Container ENTRYPOINT failed to add passwd entry for anonymous UID"
            fi
        fi
    fi
fi

while getopts "hc:p:r:i:d:l:v:u:g:" o; do
    case ${o} in
        h)
            usage
            exit 0
            ;;
        d)
            INTERPRETER_DIR=${OPTARG}
            ;;
        c)
            CALLBACK_HOST=${OPTARG} # This will be used callback host
            ;;
        p)
            PORT=${OPTARG} # This will be used for callback port
            ;;
        r)
            INTP_PORT=${OPTARG} # This will be used for interpreter process port
            ;;
        i)
            INTP_GROUP_ID=${OPTARG} # This will be used for interpreter group id
            ;;
        l)
            LOCAL_INTERPRETER_REPO=${OPTARG}
            ;;
        v)
            . "${bin}/common.sh"
            while IFS= read -r variable; do
                unset "${variable}"
            done < <(compgen -A variable ZEPPELIN_INTERPRETER_EVENT_TOKEN_GROUP_)
            while IFS= read -r variable; do
                unset "${variable}"
            done < <(compgen -A variable ZEPPELIN_INTERPRETER_COMMAND_TOKEN_GROUP_)
            export INTERPRETER_GROUP_ID="${INTP_GROUP_ID}"
            getZeppelinVersion
            ;;
        u)
            ZEPPELIN_IMPERSONATE_USER="${OPTARG}"
            ;;
        g)
            INTERPRETER_SETTING_NAME=${OPTARG}
            ;;
        esac
done


if [ -z "${PORT}" ] || [ -z "${INTERPRETER_DIR}" ]; then
    usage
    exit 1
fi

BOOTSTRAP_CALLBACK_TOKEN=""
BOOTSTRAP_COMMAND_TOKEN=""
BOOTSTRAP_CREDENTIAL_INPUT="${ZEPPELIN_INTERPRETER_CREDENTIAL_FILE-}"
YARN_REMOTE_CREDENTIAL_DIR=""

function establishDurableProcessGroup() {
  local process_group_file=${ZEPPELIN_INTERPRETER_PROCESS_GROUP_FILE-}
  if [[ -z "${process_group_file}" ]]; then
    return
  fi
  if [[ "${ZEPPELIN_INTERPRETER_PROCESS_GROUP_MEMBER-}" == "1" ]]; then
    unset ZEPPELIN_INTERPRETER_PROCESS_GROUP_MEMBER
    unset ZEPPELIN_INTERPRETER_PROCESS_GROUP_FILE
    return
  fi
  local parent_input parent metadata previous_umask group_leader observed_group status
  parent_input=$(dirname "${process_group_file}")
  if [[ -L "${parent_input}" || -e "${process_group_file}" || -L "${process_group_file}" ]]; then
    echo "Interpreter process-group record is invalid"
    exit 1
  fi
  parent=$(cd "${parent_input}" 2>/dev/null && pwd -P) || {
    echo "Interpreter process-group directory is unavailable"
    exit 1
  }
  metadata=$(launchGateObjectMetadata "${parent}") || {
    echo "Unable to verify interpreter process-group directory"
    exit 1
  }
  if [[ "${metadata}" != "$(id -u):700" ]]; then
    echo "Interpreter process-group directory is not owner-only"
    exit 1
  fi

  # Non-interactive Bash job control creates a new process group for the background child. The
  # child is held behind the admission gate and becomes the durable group leader before any
  # credential is read, downloader is run, or provider submission is made.
  set -m
  ZEPPELIN_INTERPRETER_PROCESS_GROUP_MEMBER=1 "${BASH_SOURCE[0]}" "$@" &
  group_leader=$!
  set +m
  observed_group=$(ps -o pgid= -p "${group_leader}" 2>/dev/null | tr -d '[:space:]')
  if [[ "${observed_group}" != "${group_leader}" ]]; then
    kill -TERM -- "-${group_leader}" 2>/dev/null || true
    wait "${group_leader}" 2>/dev/null || true
    echo "Unable to establish interpreter process group"
    exit 1
  fi
  previous_umask=$(umask)
  umask 077
  if ! (set -o noclobber; printf '%s:%s\n' "${group_leader}" "${group_leader}" \
      > "${process_group_file}"); then
    umask "${previous_umask}"
    kill -TERM -- "-${group_leader}" 2>/dev/null || true
    wait "${group_leader}" 2>/dev/null || true
    echo "Unable to publish interpreter process-group record"
    exit 1
  fi
  chmod 600 "${process_group_file}"
  umask "${previous_umask}"
  trap 'kill -TERM -- "-'"${group_leader}"'" 2>/dev/null || true' TERM INT HUP
  wait "${group_leader}"
  status=$?
  exit "${status}"
}

function launchGateObjectMetadata() {
  local target=$1
  if stat -f '%u:%Lp' "${target}" >/dev/null 2>&1; then
    stat -f '%u:%Lp' "${target}"
  else
    stat -c '%u:%a' "${target}"
  fi
}

function awaitDurableLaunchAdmission() {
  local gate=${ZEPPELIN_INTERPRETER_LAUNCH_GATE_FILE-}
  if [[ -z "${gate}" ]]; then
    return
  fi
  local deadline_millis=${ZEPPELIN_INTERPRETER_LAUNCH_GATE_DEADLINE_EPOCH_MILLIS-}
  if [[ ! "${deadline_millis}" =~ ^[1-9][0-9]{12}$ \
      || -z "${BOOTSTRAP_CREDENTIAL_INPUT}" ]]; then
    echo "Interpreter launch gate configuration is invalid"
    exit 1
  fi
  local gate_parent_input credential_parent_input gate_parent credential_parent
  local metadata expected_metadata now_seconds deadline_seconds
  gate_parent_input=$(dirname "${gate}")
  credential_parent_input=$(dirname "${BOOTSTRAP_CREDENTIAL_INPUT}")
  if [[ -L "${gate_parent_input}" || -L "${credential_parent_input}" ]]; then
    echo "Interpreter launch gate directory is invalid"
    exit 1
  fi
  gate_parent=$(cd "${gate_parent_input}" 2>/dev/null && pwd -P) || {
    echo "Interpreter launch gate directory is unavailable"
    exit 1
  }
  credential_parent=$(cd "${credential_parent_input}" 2>/dev/null && pwd -P) || {
    echo "Interpreter bootstrap credential directory is unavailable"
    exit 1
  }
  if [[ "${gate_parent}" != "${credential_parent}" \
      || -L "${gate_parent}" || ! -d "${gate_parent}" ]]; then
    echo "Interpreter launch gate directory is invalid"
    exit 1
  fi
  metadata=$(launchGateObjectMetadata "${gate_parent}") || {
    echo "Unable to verify interpreter launch gate directory"
    exit 1
  }
  expected_metadata="$(id -u):700"
  if [[ "${metadata}" != "${expected_metadata}" ]]; then
    echo "Interpreter launch gate directory is not owner-only"
    exit 1
  fi
  now_seconds=$(date +%s)
  deadline_seconds=$(( (deadline_millis + 999) / 1000 ))
  if (( deadline_seconds <= now_seconds || deadline_seconds - now_seconds > 600 )); then
    echo "Interpreter launch gate deadline is invalid"
    exit 1
  fi
  while [[ ! -e "${gate}" && ! -L "${gate}" ]]; do
    if (( $(date +%s) >= deadline_seconds )); then
      echo "Interpreter launch was not durably admitted before deadline"
      exit 1
    fi
    sleep 0.05
  done
  if [[ -L "${gate}" || ! -f "${gate}" ]]; then
    echo "Interpreter launch gate is invalid"
    exit 1
  fi
  metadata=$(launchGateObjectMetadata "${gate}") || {
    echo "Unable to verify interpreter launch gate"
    exit 1
  }
  if [[ "${metadata}" != "$(id -u):600" \
      || "$(<"${gate}")" != "release" ]]; then
    echo "Interpreter launch gate is invalid"
    exit 1
  fi
  if ! rm -f -- "${gate}"; then
    echo "Interpreter launch gate is invalid"
    exit 1
  fi
  unset ZEPPELIN_INTERPRETER_LAUNCH_GATE_FILE
  unset ZEPPELIN_INTERPRETER_LAUNCH_GATE_DEADLINE_EPOCH_MILLIS
}

# Establish the durable OS process group before waiting for admission. No bootstrap credential,
# downloader, provider submission, or callback is reachable until the server has durably recorded
# its exact leader birth identity and process-group ID.
establishDurableProcessGroup "$@"
awaitDurableLaunchAdmission

if [[ "${ZEPPELIN_INTERPRETER_LAUNCHER-}" == "yarn" \
    && ! -f "${BOOTSTRAP_CREDENTIAL_INPUT}" ]]; then
  REMOTE_CREDENTIAL_URI="${ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_URI-}"
  REMOTE_CREDENTIAL_READY_URI="${ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_READY_URI-}"
  REMOTE_CREDENTIAL_TIMEOUT_SECONDS="${ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_TIMEOUT_SECONDS-}"
  if [[ -z "${REMOTE_CREDENTIAL_URI}" \
      || -z "${REMOTE_CREDENTIAL_READY_URI}" \
      || ! "${REMOTE_CREDENTIAL_TIMEOUT_SECONDS}" =~ ^[1-9][0-9]*$ \
      || ! -x "$(command -v hadoop)" ]]; then
    echo "YARN interpreter bootstrap credential channel is unavailable"
    exit 1
  fi
  YARN_REMOTE_CREDENTIAL_DIR=$(mktemp -d \
    "${TMPDIR:-/tmp}/zeppelin-yarn-credential.XXXXXX")
  chmod 700 "${YARN_REMOTE_CREDENTIAL_DIR}"
  BOOTSTRAP_CREDENTIAL_INPUT="${YARN_REMOTE_CREDENTIAL_DIR}/credential"
  remote_credential_deadline=$(( $(date +%s) + REMOTE_CREDENTIAL_TIMEOUT_SECONDS ))
  while ! hadoop fs -test -e "${REMOTE_CREDENTIAL_READY_URI}"; do
    if (( $(date +%s) >= remote_credential_deadline )); then
      rmdir "${YARN_REMOTE_CREDENTIAL_DIR}" 2>/dev/null || true
      echo "Timed out waiting for durably admitted YARN interpreter credentials"
      exit 1
    fi
    sleep 1
  done
  if ! hadoop fs -copyToLocal "${REMOTE_CREDENTIAL_URI}" \
      "${BOOTSTRAP_CREDENTIAL_INPUT}"; then
    rmdir "${YARN_REMOTE_CREDENTIAL_DIR}" 2>/dev/null || true
    echo "Unable to receive YARN interpreter bootstrap credentials"
    exit 1
  fi
  chmod 600 "${BOOTSTRAP_CREDENTIAL_INPUT}"
  if ! hadoop fs -rm -f "${REMOTE_CREDENTIAL_URI}" >/dev/null \
      || ! hadoop fs -rm -f "${REMOTE_CREDENTIAL_READY_URI}" >/dev/null; then
    rm -f -- "${BOOTSTRAP_CREDENTIAL_INPUT}"
    rmdir "${YARN_REMOTE_CREDENTIAL_DIR}" 2>/dev/null || true
    echo "Unable to consume YARN interpreter bootstrap credentials"
    exit 1
  fi
fi
if [[ -n "${ZEPPELIN_INTERPRETER_EVENT_TOKEN-}" \
    || -n "${ZEPPELIN_INTERPRETER_COMMAND_TOKEN-}" \
    || -z "${BOOTSTRAP_CREDENTIAL_INPUT}" \
    || ! -f "${BOOTSTRAP_CREDENTIAL_INPUT}" \
    || -L "${BOOTSTRAP_CREDENTIAL_INPUT}" ]]; then
  echo "Interpreter bootstrap credential file is unavailable or invalid"
  exit 1
fi
exec 3< "${BOOTSTRAP_CREDENTIAL_INPUT}"
IFS= read -r BOOTSTRAP_CALLBACK_TOKEN <&3 || true
IFS= read -r BOOTSTRAP_COMMAND_TOKEN <&3 || true
exec 3<&-
if ! rm -f -- "${BOOTSTRAP_CREDENTIAL_INPUT}"; then
  echo "Unable to consume interpreter bootstrap credential file"
  exit 1
fi
if [[ -n "${YARN_REMOTE_CREDENTIAL_DIR}" ]]; then
  rmdir "${YARN_REMOTE_CREDENTIAL_DIR}" 2>/dev/null || true
fi
unset ZEPPELIN_INTERPRETER_CREDENTIAL_FILE
unset ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_URI
unset ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_READY_URI
unset ZEPPELIN_INTERPRETER_REMOTE_CREDENTIAL_TIMEOUT_SECONDS
unset ZEPPELIN_INTERPRETER_EVENT_TOKEN ZEPPELIN_INTERPRETER_COMMAND_TOKEN
if [[ ! "${BOOTSTRAP_CALLBACK_TOKEN}" =~ ^[A-Za-z0-9_-]{43}$ \
    || ! "${BOOTSTRAP_COMMAND_TOKEN}" =~ ^[A-Za-z0-9_-]{43}$ ]]; then
  echo "Interpreter bootstrap credential file contents are invalid"
  exit 1
fi

. "${bin}/common.sh"
while IFS= read -r variable; do
    unset "${variable}"
done < <(compgen -A variable ZEPPELIN_INTERPRETER_EVENT_TOKEN_GROUP_)
while IFS= read -r variable; do
    unset "${variable}"
done < <(compgen -A variable ZEPPELIN_INTERPRETER_COMMAND_TOKEN_GROUP_)
unset ZEPPELIN_INTERPRETER_EVENT_TOKEN ZEPPELIN_INTERPRETER_COMMAND_TOKEN
unset ZEPPELIN_INTERPRETER_CREDENTIAL_FILE
export INTERPRETER_GROUP_ID="${INTP_GROUP_ID}"

check_java_version

ZEPPELIN_INTERPRETER_API_JAR=$(find "${ZEPPELIN_HOME}/interpreter" -name 'zeppelin-interpreter-shaded-*.jar')
ZEPPELIN_INTP_CLASSPATH+=":${CLASSPATH}:${ZEPPELIN_INTERPRETER_API_JAR}"

# construct classpath
if [[ -d "${ZEPPELIN_HOME}/zeppelin-interpreter/target/classes" ]]; then
  ZEPPELIN_INTP_CLASSPATH+=":${ZEPPELIN_HOME}/zeppelin-interpreter/target/classes"
fi

# add test classes for unittest
if [[ -d "${ZEPPELIN_HOME}/zeppelin-server/target/test-classes" ]]; then
  ZEPPELIN_INTP_CLASSPATH+=":${ZEPPELIN_HOME}/zeppelin-server/target/test-classes"
  addJarInDirForIntp "${ZEPPELIN_HOME}/zeppelin-server/target/test-classes"
fi

addJarInDirForIntp "${ZEPPELIN_HOME}/zeppelin-interpreter-shaded/target"

HOSTNAME=$(hostname)
ZEPPELIN_SERVER=org.apache.zeppelin.interpreter.remote.RemoteInterpreterServer

INTERPRETER_ID=$(basename "${INTERPRETER_DIR}")
if [[ "${INTERPRETER_ID}" != "flink" ]]; then
  # don't add interpreter jar for flink, FlinkInterpreterLauncher will choose the right interpreter jar based
  # on scala version of current FLINK_HOME.
  addJarInDirForIntp "${INTERPRETER_DIR}"
fi

ZEPPELIN_PID="${ZEPPELIN_PID_DIR}/zeppelin-interpreter-${INTP_GROUP_ID}-${ZEPPELIN_IDENT_STRING}-${HOSTNAME}-${PORT}.pid"

if [[ "${ZEPPELIN_INTERPRETER_LAUNCHER}" == "yarn" ]]; then
    # {LOG_DIRS} is env name in yarn container which point to the log dirs of container
    # split the log dirs to array and use the first one
    IFS=','
    read -ra LOG_DIRS_ARRAY <<< "${LOG_DIRS}"
    ZEPPELIN_LOG_DIR=${LOG_DIRS_ARRAY[0]}
fi

ZEPPELIN_LOGFILE="${ZEPPELIN_LOG_DIR}/zeppelin-interpreter-${INTERPRETER_GROUP_ID}-"

if [[ -z "$ZEPPELIN_IMPERSONATE_CMD" ]]; then
    if [[ "${INTERPRETER_ID}" != "spark" || "$ZEPPELIN_IMPERSONATE_SPARK_PROXY_USER" == "false" ]]; then
        ZEPPELIN_IMPERSONATE_RUN_CMD=("ssh" "${ZEPPELIN_IMPERSONATE_USER}@localhost")
    fi
else
    ZEPPELIN_IMPERSONATE_RUN_CMD=("${ZEPPELIN_IMPERSONATE_CMD[@]}")
fi


if [[ -n "$ZEPPELIN_IMPERSONATE_USER" ]]; then
    ZEPPELIN_LOGFILE+="${ZEPPELIN_IMPERSONATE_USER}-"
fi
ZEPPELIN_LOGFILE+="${ZEPPELIN_IDENT_STRING}-${HOSTNAME}.log"
JAVA_INTP_OPTS+=" -Dzeppelin.log.file=${ZEPPELIN_LOGFILE}"

if [[ ! -d "${ZEPPELIN_LOG_DIR}" ]]; then
  echo "Log dir doesn't exist, create ${ZEPPELIN_LOG_DIR}"
  mkdir -p "${ZEPPELIN_LOG_DIR}"
fi

# set spark related env variables
if [[ "${INTERPRETER_ID}" == "spark" ]]; then

  # run kinit
  if [[ -n "${ZEPPELIN_SERVER_KERBEROS_KEYTAB}" ]] && [[ -n "${ZEPPELIN_SERVER_KERBEROS_PRINCIPAL}" ]]; then
    kinit -kt "${ZEPPELIN_SERVER_KERBEROS_KEYTAB}" "${ZEPPELIN_SERVER_KERBEROS_PRINCIPAL}"
  fi
  if [[ -n "${SPARK_HOME}" ]]; then
    export SPARK_SUBMIT="${SPARK_HOME}/bin/spark-submit"
    SPARK_APP_JAR="$(ls "${ZEPPELIN_HOME}"/interpreter/spark/spark-interpreter*.jar)"
    # This will evantually passes SPARK_APP_JAR to classpath of SparkIMain
    ZEPPELIN_INTP_CLASSPATH+=":${SPARK_APP_JAR}"

    py4j=("${SPARK_HOME}"/python/lib/py4j-*-src.zip)
    # pick the first match py4j zip - there should only be one
    export PYTHONPATH="$SPARK_HOME/python/:$PYTHONPATH"
    export PYTHONPATH="${py4j[0]}:$PYTHONPATH"
  else
    echo "No SPARK_HOME is specified"
    exit -1
  fi

  if [[ -n "${HADOOP_CONF_DIR}" ]] && [[ -d "${HADOOP_CONF_DIR}" ]]; then
    ZEPPELIN_INTP_CLASSPATH+=":${HADOOP_CONF_DIR}"
    export HADOOP_CONF_DIR=${HADOOP_CONF_DIR}
  else
    # autodetect HADOOP_CONF_HOME by heuristic
    if [[ -n "${HADOOP_HOME}" ]] && [[ -z "${HADOOP_CONF_DIR}" ]]; then
      if [[ -d "${HADOOP_HOME}/etc/hadoop" ]]; then
        export HADOOP_CONF_DIR="${HADOOP_HOME}/etc/hadoop"
      elif [[ -d "/etc/hadoop/conf" ]]; then
        export HADOOP_CONF_DIR="/etc/hadoop/conf"
      fi
    fi
  fi

elif [[ "${INTERPRETER_ID}" == "hbase" ]]; then
  if [[ -n "${HBASE_CONF_DIR}" ]]; then
    ZEPPELIN_INTP_CLASSPATH+=":${HBASE_CONF_DIR}"
  elif [[ -n "${HBASE_HOME}" ]]; then
    ZEPPELIN_INTP_CLASSPATH+=":${HBASE_HOME}/conf"
  else
    echo "HBASE_HOME and HBASE_CONF_DIR are not set, configuration might not be loaded"
  fi

elif [[ "${INTERPRETER_ID}" == "flink" ]]; then
  addEachJarInDirRecursiveForIntp "${FLINK_HOME}/lib"

  FLINK_PYTHON_JAR=$(find "${FLINK_HOME}/opt" -name 'flink-python_*.jar')
  ZEPPELIN_INTP_CLASSPATH+=":${FLINK_PYTHON_JAR}:${FLINK_APP_JAR}"

  if [[ -n "${HADOOP_CONF_DIR}" ]] && [[ -d "${HADOOP_CONF_DIR}" ]]; then
    ZEPPELIN_INTP_CLASSPATH+=":${HADOOP_CONF_DIR}"
    # Don't use `hadoop classpath` if flink-hadoop-shaded in in lib folder
    flink_hadoop_shaded_jar=$(find "${FLINK_HOME}/lib" -name 'flink-shaded-hadoop-*.jar')
    if [[ -n "$flink_hadoop_shaded_jar" ]]; then
      echo ""
    else
      if [[ ! ( -x "$(command -v hadoop)" ) && ( "${ZEPPELIN_INTERPRETER_LAUNCHER}" != "yarn" ) ]]; then
        echo 'Error: hadoop is not in PATH when HADOOP_CONF_DIR is specified and no flink-shaded-hadoop jar '
        exit 1
      fi
      ZEPPELIN_INTP_CLASSPATH+=":$(hadoop classpath)"
    fi
    export HADOOP_CONF_DIR=${HADOOP_CONF_DIR}
  else
    # autodetect HADOOP_CONF_HOME by heuristic
    if [[ -n "${HADOOP_HOME}" ]] && [[ -z "${HADOOP_CONF_DIR}" ]]; then
      if [[ -d "${HADOOP_HOME}/etc/hadoop" ]]; then
        export HADOOP_CONF_DIR="${HADOOP_HOME}/etc/hadoop"
      elif [[ -d "/etc/hadoop/conf" ]]; then
        export HADOOP_CONF_DIR="/etc/hadoop/conf"
      fi
    fi
  fi

fi

DOWNLOADER_CREDENTIAL_DIR=""
DOWNLOADER_CREDENTIAL_FILE=""
function cleanupDownloaderCredentials() {
  if [[ -n "${DOWNLOADER_CREDENTIAL_FILE}" ]]; then
    rm -f -- "${DOWNLOADER_CREDENTIAL_FILE}"
  fi
  if [[ -n "${DOWNLOADER_CREDENTIAL_DIR}" ]]; then
    rmdir "${DOWNLOADER_CREDENTIAL_DIR}" 2>/dev/null || true
  fi
  unset ZEPPELIN_INTERPRETER_CREDENTIAL_FILE
}

previous_umask=$(umask)
umask 077
DOWNLOADER_CREDENTIAL_DIR=$(mktemp -d \
  "${ZEPPELIN_PID_DIR}/zeppelin-interpreter-downloader.XXXXXX")
DOWNLOADER_CREDENTIAL_FILE="${DOWNLOADER_CREDENTIAL_DIR}/credential"
if ! (set -o noclobber; printf '%s\n%s\n' "${BOOTSTRAP_CALLBACK_TOKEN}" \
    "${BOOTSTRAP_COMMAND_TOKEN}" > "${DOWNLOADER_CREDENTIAL_FILE}"); then
  umask "${previous_umask}"
  cleanupDownloaderCredentials
  echo "Unable to stage interpreter downloader credentials"
  exit 1
fi
chmod 600 "${DOWNLOADER_CREDENTIAL_FILE}"
export ZEPPELIN_INTERPRETER_CREDENTIAL_FILE="${DOWNLOADER_CREDENTIAL_FILE}"
umask "${previous_umask}"
if ! downloadInterpreterLibraries; then
  cleanupDownloaderCredentials
  echo "Interpreter library synchronization failed"
  exit 1
fi
cleanupDownloaderCredentials
addJarInDirForIntp "${LOCAL_INTERPRETER_REPO}"

CREDENTIAL_WORK_DIR=""
WAIT_FOR_LAUNCH_CLEANUP=false
function prepareDistributedCredentials() {
  if [[ -z "${BOOTSTRAP_CALLBACK_TOKEN}" \
      || -z "${BOOTSTRAP_COMMAND_TOKEN}" ]]; then
    echo "Interpreter bootstrap credentials are unavailable"
    exit 1
  fi
  local previous_umask
  previous_umask=$(umask)
  umask 077
  CREDENTIAL_WORK_DIR=$(mktemp -d \
    "${ZEPPELIN_PID_DIR}/zeppelin-interpreter-credentials.XXXXXX")
  DISTRIBUTED_CREDENTIAL_FILE="${CREDENTIAL_WORK_DIR}/zeppelin-interpreter-credential"
  printf '%s\n%s\n' "${BOOTSTRAP_CALLBACK_TOKEN}" \
    "${BOOTSTRAP_COMMAND_TOKEN}" > "${DISTRIBUTED_CREDENTIAL_FILE}"
  chmod 600 "${DISTRIBUTED_CREDENTIAL_FILE}"
  BOOTSTRAP_CALLBACK_TOKEN=""
  BOOTSTRAP_COMMAND_TOKEN=""
  WAIT_FOR_LAUNCH_CLEANUP=true
  umask "${previous_umask}"
  trap 'rm -f "${DISTRIBUTED_CREDENTIAL_FILE}"; rmdir "${CREDENTIAL_WORK_DIR}" 2>/dev/null || true' EXIT
}

LOCAL_CREDENTIAL_FILE=""
function prepareLocalCredentials() {
  if [[ -z "${BOOTSTRAP_CALLBACK_TOKEN}" \
      || -z "${BOOTSTRAP_COMMAND_TOKEN}" ]]; then
    echo "Interpreter bootstrap credentials are unavailable"
    exit 1
  fi
  local previous_umask
  previous_umask=$(umask)
  umask 077
  LOCAL_CREDENTIAL_FILE=$(mktemp \
    "${ZEPPELIN_PID_DIR}/zeppelin-interpreter-credential.XXXXXX")
  printf '%s\n%s\n' "${BOOTSTRAP_CALLBACK_TOKEN}" \
    "${BOOTSTRAP_COMMAND_TOKEN}" > "${LOCAL_CREDENTIAL_FILE}"
  chmod 600 "${LOCAL_CREDENTIAL_FILE}"
  export ZEPPELIN_INTERPRETER_CREDENTIAL_FILE="${LOCAL_CREDENTIAL_FILE}"
  BOOTSTRAP_CALLBACK_TOKEN=""
  BOOTSTRAP_COMMAND_TOKEN=""
  umask "${previous_umask}"
  trap 'rm -f "${LOCAL_CREDENTIAL_FILE}"' EXIT
}

if [[ -n "$ZEPPELIN_IMPERSONATE_USER" ]]; then
  if [[ "${INTERPRETER_ID}" != "spark" || "$ZEPPELIN_IMPERSONATE_SPARK_PROXY_USER" == "false" ]]; then
    IFS=' ' read -r -a JAVA_INTP_OPTS_ARRAY <<< "${JAVA_INTP_OPTS}"
    IFS=' ' read -r -a ZEPPELIN_INTP_MEM_ARRAY <<< "${ZEPPELIN_INTP_MEM}"
    printf -v COMMAND_STRING '%q ' "${ZEPPELIN_RUNNER}" "${JAVA_INTP_OPTS_ARRAY[@]}" \
      "${ZEPPELIN_INTP_MEM_ARRAY[@]}" -cp \
      "${ZEPPELIN_INTP_CLASSPATH_OVERRIDES}:${ZEPPELIN_INTP_CLASSPATH}" \
      "${ZEPPELIN_SERVER}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}"
    REMOTE_ENV_COMMAND=""
    if [[ -f "${ZEPPELIN_CONF_DIR}/zeppelin-env.sh" ]]; then
      printf -v REMOTE_ENV_FILE '%q' "${ZEPPELIN_CONF_DIR}/zeppelin-env.sh"
      REMOTE_ENV_COMMAND="source ${REMOTE_ENV_FILE}; "
    fi
    COMMAND_STRING="${REMOTE_ENV_COMMAND}"'umask 077 && IFS= read -r ZEPPELIN_INTERPRETER_EVENT_TOKEN && IFS= read -r ZEPPELIN_INTERPRETER_COMMAND_TOKEN && ZEPPELIN_INTERPRETER_CREDENTIAL_FILE=$(mktemp "${TMPDIR:-/tmp}/zeppelin-interpreter-credential.XXXXXX") && printf "%s\n%s\n" "$ZEPPELIN_INTERPRETER_EVENT_TOKEN" "$ZEPPELIN_INTERPRETER_COMMAND_TOKEN" > "$ZEPPELIN_INTERPRETER_CREDENTIAL_FILE" && chmod 600 "$ZEPPELIN_INTERPRETER_CREDENTIAL_FILE" && export ZEPPELIN_INTERPRETER_CREDENTIAL_FILE && unset ZEPPELIN_INTERPRETER_EVENT_TOKEN ZEPPELIN_INTERPRETER_COMMAND_TOKEN && exec '"${COMMAND_STRING}"'; status=$?; rm -f -- "$ZEPPELIN_INTERPRETER_CREDENTIAL_FILE"; exit "$status"'
    INTERPRETER_RUN_COMMAND=("${ZEPPELIN_IMPERSONATE_RUN_CMD[@]}" "${COMMAND_STRING}")
    USE_IMPERSONATION=true
  fi
fi

if [[ "${USE_IMPERSONATION}" == true ]]; then
  :
elif [[ -n "${SPARK_SUBMIT}" ]]; then
  IFS=' ' read -r -a SPARK_SUBMIT_OPTIONS_ARRAY <<< "${SPARK_SUBMIT_OPTIONS}"
  IFS='|' read -r -a ZEPPELIN_SPARK_CONF_ARRAY <<< "${ZEPPELIN_SPARK_CONF}"
  if [[ "${ZEPPELIN_SPARK_YARN_CLUSTER}" == "true"  ]]; then
    prepareDistributedCredentials
    INTERPRETER_RUN_COMMAND+=("${SPARK_SUBMIT}" "--class" "${ZEPPELIN_SERVER}" "--files" "${DISTRIBUTED_CREDENTIAL_FILE}#zeppelin-interpreter-credential" "--driver-java-options" "${SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF} ${JAVA_INTP_OPTS}" "${SPARK_SUBMIT_OPTIONS_ARRAY[@]}" "${ZEPPELIN_SPARK_CONF_ARRAY[@]}" "${SPARK_APP_JAR}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}")
  elif [[ "${ZEPPELIN_SPARK_CLUSTER}" == "true" ]]; then
    prepareDistributedCredentials
    INTERPRETER_RUN_COMMAND+=("${SPARK_SUBMIT}" "--class" "${ZEPPELIN_SERVER}" "--files" "${DISTRIBUTED_CREDENTIAL_FILE}#zeppelin-interpreter-credential" "--driver-class-path" "${ZEPPELIN_INTP_CLASSPATH_OVERRIDES}:${ZEPPELIN_INTP_CLASSPATH}" "--driver-java-options" "${SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF} ${JAVA_INTP_OPTS}" "${SPARK_SUBMIT_OPTIONS_ARRAY[@]}" "${ZEPPELIN_SPARK_CONF_ARRAY[@]}" "${SPARK_APP_JAR}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}")
  else
    prepareLocalCredentials
    INTERPRETER_RUN_COMMAND+=("${SPARK_SUBMIT}" "--class" "${ZEPPELIN_SERVER}" "--driver-class-path" "${ZEPPELIN_INTP_CLASSPATH_OVERRIDES}:${ZEPPELIN_INTP_CLASSPATH}" "--driver-java-options" "${SPARK_DRIVER_EXTRAJAVAOPTIONS_CONF} ${JAVA_INTP_OPTS}" "${SPARK_SUBMIT_OPTIONS_ARRAY[@]}" "${ZEPPELIN_SPARK_CONF_ARRAY[@]}" "${SPARK_APP_JAR}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}")
  fi
elif [[ -n "${ZEPPELIN_FLINK_APPLICATION_MODE}" ]]; then
  IFS='|' read -r -a ZEPPELIN_FLINK_APPLICATION_MODE_CONF_ARRAY <<< "${ZEPPELIN_FLINK_APPLICATION_MODE_CONF}"
  prepareDistributedCredentials
  if [[ "${ZEPPELIN_FLINK_APPLICATION_MODE}" == yarn-application* ]]; then
    FLINK_CREDENTIAL_SHIP_OPTION="yarn.ship-files=${DISTRIBUTED_CREDENTIAL_FILE}"
  elif [[ "${ZEPPELIN_FLINK_APPLICATION_MODE}" == kubernetes-application* ]]; then
    FLINK_CREDENTIAL_SHIP_OPTION="kubernetes.ship-files=${DISTRIBUTED_CREDENTIAL_FILE}"
  else
    echo "Secure interpreter credential delivery is unavailable for ${ZEPPELIN_FLINK_APPLICATION_MODE}"
    exit 1
  fi
  INTERPRETER_RUN_COMMAND+=("${FLINK_HOME}/bin/flink" "run-application" "-c" "${ZEPPELIN_SERVER}" "-t" "${ZEPPELIN_FLINK_APPLICATION_MODE}" "-D" "${FLINK_CREDENTIAL_SHIP_OPTION}" "${ZEPPELIN_FLINK_APPLICATION_MODE_CONF_ARRAY[@]}" "${FLINK_APP_JAR}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}")
else
  prepareLocalCredentials
  IFS=' ' read -r -a JAVA_INTP_OPTS_ARRAY <<< "${JAVA_INTP_OPTS}"
  IFS=' ' read -r -a ZEPPELIN_INTP_MEM_ARRAY <<< "${ZEPPELIN_INTP_MEM}"
  INTERPRETER_RUN_COMMAND+=("${ZEPPELIN_RUNNER}" "${JAVA_INTP_OPTS_ARRAY[@]}" "${ZEPPELIN_INTP_MEM_ARRAY[@]}" "-cp" "${ZEPPELIN_INTP_CLASSPATH_OVERRIDES}:${ZEPPELIN_INTP_CLASSPATH}" "${ZEPPELIN_SERVER}" "${CALLBACK_HOST}" "${PORT}" "${INTP_GROUP_ID}" "${INTP_PORT}")
fi

# Don't remove this echo, it is for diagnose, this line of output will be redirected to java log4j output.
# Output that starts with `[INFO]` will be redirected to log4j INFO output. Other outputs from interpreter.sh
# will be redirected to log4j DEBUG output.
INTERPRETER_LOG_COMMAND="${INTERPRETER_RUN_COMMAND[*]}"
echo "[INFO] Interpreter launch command: ${INTERPRETER_LOG_COMMAND}"
if [[ "${USE_IMPERSONATION}" == true ]]; then
  printf '%s\n%s\n' "${BOOTSTRAP_CALLBACK_TOKEN}" \
    "${BOOTSTRAP_COMMAND_TOKEN}" | "${INTERPRETER_RUN_COMMAND[@]}"
  status=$?
  BOOTSTRAP_CALLBACK_TOKEN=""
  BOOTSTRAP_COMMAND_TOKEN=""
  exit ${status}
fi
if [[ "${WAIT_FOR_LAUNCH_CLEANUP}" == true ]]; then
  "${INTERPRETER_RUN_COMMAND[@]}"
  exit $?
fi
exec "${INTERPRETER_RUN_COMMAND[@]}"
