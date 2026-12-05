#!/usr/bin/env bash
# on-central.sh <group> <artifact> <version>: is that version's jar on Maven Central?
# Exit 0: it is. 1: it isn't (repo1 says 404 and isn't throttling). 2: couldn't tell, because every source throttled us.
# repo1 throttles GitHub's runners with 429s, 403s, and even 404s that carry retry-after, so those are retried with
# backoff (retry-after honoured up to 60 s), and then search.maven.org is asked instead. ON_CENTRAL_REPO,
# ON_CENTRAL_SEARCH and ON_CENTRAL_MAX_WAIT override the two hosts and the cap, for tests.
set -uo pipefail
g=$1 a=$2 v=$3
repo=${ON_CENTRAL_REPO:-https://repo1.maven.org/maven2}; search=${ON_CENTRAL_SEARCH:-https://search.maven.org}; cap=${ON_CENTRAL_MAX_WAIT:-60}
url="$repo/${g//.//}/$a/$v/$a-$v.jar"
wait=5
for try in 1 2 3 4 5 6; do
  h=$(curl -sSI --max-time 30 "$url" 2>/dev/null) || h=""
  code=$(printf '%s\n' "$h" | awk 'toupper($1) ~ /^HTTP/ {c=$2} END {print c+0}')
  ra=$(printf '%s\n' "$h" | tr -d '\r' | awk -F': *' 'tolower($1)=="retry-after" {print $2}' | tail -1)
  case $code in
    200) echo "$a $v is on Maven Central"; exit 0 ;;
    404) [ -z "$ra" ] && { echo "$a $v isn't on Maven Central (repo1: 404)"; exit 1; } ;;
  esac
  echo "repo1 answered ${code:-nothing}${ra:+ with retry-after $ra}: throttled or unavailable (try $try)" >&2
  s=$wait; [[ $ra =~ ^[0-9]+$ ]] && s=$ra; (( s > cap )) && s=$cap
  (( try < 6 )) && sleep "$s"
  wait=$(( wait * 2 ))
done
# repo1 kept throttling: Maven Central's search index has the same releases.
n=$(curl -sS --retry 3 --max-time 30 "$search/solrsearch/select?q=g:$g+AND+a:$a+AND+v:$v&rows=1&wt=json" 2>/dev/null \
    | jq -r '.response.numFound // empty' 2>/dev/null)
case $n in
  ''|*[!0-9]*) echo "couldn't tell whether $a $v is on Maven Central: repo1 throttled every try and search.maven.org didn't answer"; exit 2 ;;
  0) echo "$a $v isn't on Maven Central (search.maven.org: none)"; exit 1 ;;
  *) echo "$a $v is on Maven Central (search.maven.org; repo1 was throttling)"; exit 0 ;;
esac
