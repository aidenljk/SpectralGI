#!/bin/bash
# Polls the render hosts every 10 min; exits (waking the agent) when a host logs a new milestone (a "DONE" line in
# out/queue.log or an encoded shot, "=== done" in out/*/render.log), is unreachable for 3 polls, or wrote no output
# file for 90 min. Hosts: $HOSTS (default ./hosts.txt, not committed: "<name> <ip> <ssh port> <instance id> <gpus>" per
# line); state (milestone counts, state-<host>) and done.txt (hosts to skip) live next to it. SSH key: $SSH_KEY if set.
HOSTS=${HOSTS:-hosts.txt}; S=$(dirname "$HOSTS")
KEYOPT=${SSH_KEY:+-i $SSH_KEY}
declare -A miss
while true; do
  while read name ip port id gpus; do
    grep -qx "$name" "$S/done.txt" 2>/dev/null && continue
    r=$(timeout 60 ssh -n $KEYOPT -o StrictHostKeyChecking=accept-new -o ConnectTimeout=20 -o ServerAliveInterval=10 -p $port root@$ip \
      'n=$(( $(cat /opt/sgi/out/queue.log 2>/dev/null | grep -c DONE) + $(cat /opt/sgi/out/*/render.log 2>/dev/null | grep -c "=== done") )); fresh=$(find /opt/sgi/out -newermt "-90 min" -type f 2>/dev/null | head -1); echo "STAT $n ${fresh:+fresh}"' 2>/dev/null | grep STAT)
    if [ -z "$r" ]; then miss[$name]=$(( ${miss[$name]:-0} + 1 )); [ ${miss[$name]} -ge 3 ] && { echo "$(date +%T) $name UNREACHABLE"; exit 0; }; continue; fi
    miss[$name]=0
    set -- $r
    seen=$(cat "$S/state-$name" 2>/dev/null || echo -1)
    if [ "$seen" = -1 ]; then echo $2 > "$S/state-$name"
    elif [ "$2" -gt "$seen" ]; then echo $2 > "$S/state-$name"; echo "$(date +%T) $name MILESTONE ($seen -> $2)"; exit 0; fi
    [ -z "$3" ] && { echo "$(date +%T) $name STALLED (no new output for 90 min)"; exit 0; }
  done < "$HOSTS"
  sleep 600
done
