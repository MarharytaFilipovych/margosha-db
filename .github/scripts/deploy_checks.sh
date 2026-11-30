# Functions of the deploy job. GitHub's runner is outside the VPC, so it asks the coordinator through SSM Run Command,
# and the coordinator can reach every replica.

on_instance() {
  local instance="$1" list="" command id status
  shift
  for command in "$@"; do
    list="$list${list:+,}\"$command\""
  done
  id=$(aws ssm send-command --instance-ids "$instance" --document-name AWS-RunShellScript --timeout-seconds 30 \
    --parameters "{\"commands\":[$list]}" --query Command.CommandId --output text 2> /dev/null) || return 1
  for _ in {1..20}; do
    sleep 2
    status=$(aws ssm get-command-invocation --command-id "$id" --instance-id "$instance" \
      --query Status --output text 2> /dev/null || true)
    case "$status" in
      Success)
        aws ssm get-command-invocation --command-id "$id" --instance-id "$instance" \
          --query StandardOutputContent --output text
        return ;;
      Failed | Cancelled | TimedOut)
        return 1 ;;
    esac
  done
  return 1
}

# Prints why a deploy has to wait, or nothing when no scaling action runs.
scaling_action() {
  local coordinator="$1" last status attempt
  if ! last=$(aws ssm get-parameter --name /margosha/scaling/last-action --query Parameter.Value --output text 2>&1); then
    if [[ "$last" != *ParameterNotFound* ]]; then
      echo "the last scaling action could not be read: $last"
      return
    fi
    last=""
  fi
  if [[ "$last" =~ \"done\":\ *false ]]; then
    echo "a scaling action is not finished: $last"
    return
  fi
  if [ -z "$coordinator" ]; then
    return
  fi
  for attempt in 1 2 3; do
    if status=$(on_instance "$coordinator" "curl -s -m 5 http://localhost:$API_PORT/migration"); then
      if [[ "$status" =~ \"running\":\ *true ]]; then
        echo "records are moving: $status"
      fi
      return
    fi
  done
  # A coordinator that is down must not stop the deploy that repairs it. A copy it had started begins again when it runs.
  echo "::warning::The coordinator did not give its migration status, so the deploy goes on without it." >&2
}

# Succeeds when the node at this IP answers with the version being deployed, and its health is UP.
runs_version() {
  local id="$1" ip="$2" url answer info health
  url="http://$ip:$API_PORT/actuator"
  answer=$(on_instance "$COORD" "curl -s -m 5 -w ' %{http_code}' $url/info" "echo" "curl -s -m 5 $url/health" "true") || return 1
  info=$(head -n 1 <<< "$answer")
  health=$(tail -n +2 <<< "$answer")
  case "$info" in
    *" 200")
      [[ "$info" == *"\"version\":\"$VERSION\""* ]] && [[ "$health" == *'"status":"UP"'* ]] ;;
    *" 404")
      started_new_jar "$id" ;;
    *)
      return 1 ;;
  esac
}

console() {
  aws ec2 get-console-output --instance-id "$1" --latest --output text 2> /dev/null || true
}

since() {
  grep -E "$1" | grep -oE '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}' | awk -v s="$SINCE" '$0 >= s'
}

started_new_jar() {
  local log
  log=$(console "$1")
  [[ "$log" == *"releases/$VERSION/margosha.jar, sha256 $JAR_HASH"* ]] && [ -n "$(since 'Running as' <<< "$log")" ]
}
