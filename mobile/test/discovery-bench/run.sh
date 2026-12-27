#!/bin/bash
# Times the TV scan before (origin/main logic) and after (quick scan) against local mocks only:
# a fake Roku on 127.0.0.1, a unicast stand-in for SSDP, and 254 silent "dead hosts".
# Nothing goes to the LAN or a real TV.
#   cd mobile/test/discovery-bench && swiftc -O harness.swift -o harness && ./run.sh
cd "$(dirname "$0")"
D='"ssdp_port":19000,"dead_base":41000,"dead_n":254'
one() { # name mock-json subnet-spec reps
  python3 mock.py "$2" > mock.out 2>&1 & M=$!
  for i in $(seq 50); do grep -q ready mock.out && break; sleep 0.2; done
  for r in $(seq "$4"); do for m in old new; do ./harness $m 19000 41000 "$3" | sed "s|^|$1 |"; done; done
  kill $M 2>/dev/null; wait $M 2>/dev/null; rm -f mock.out
}
one one_tv_answers_ssdp "{\"tvs\":[{\"port\":18061,\"ssdp_delay\":0.05,\"name\":\"A\"}],$D}" "150:18061" 3
one multicast_blocked   "{\"tvs\":[{\"port\":18061,\"ssdp_delay\":null,\"name\":\"A\"}],$D}" "77:18061" 2
one two_tvs_2nd_at_0.3s "{\"tvs\":[{\"port\":18061,\"ssdp_delay\":0.05,\"name\":\"A\"},{\"port\":18062,\"ssdp_delay\":0.3,\"name\":\"B\"}],$D}" "150:18061,151:18062" 2
one two_tvs_2nd_at_1.5s "{\"tvs\":[{\"port\":18061,\"ssdp_delay\":0.05,\"name\":\"A\"},{\"port\":18062,\"ssdp_delay\":1.5,\"name\":\"B\"}],$D}" "150:18061,151:18062" 2
one no_tv               "{\"tvs\":[],$D}" "" 2
one slow_tv_0.4s        "{\"tvs\":[{\"port\":18061,\"ssdp_delay\":0.4,\"http_delay\":0.4,\"name\":\"A\"}],$D}" "150:18061" 2
