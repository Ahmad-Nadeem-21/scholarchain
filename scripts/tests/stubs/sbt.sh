#!/usr/bin/env bash
# Stub sbt for scripts/tests/run-fixtures.sh. Makes no call to anything.
printf 'sbt %s\n' "$*" >>"${STUB_LOG:?}"
case "$*" in
  *packageJobs*)
    for m in hadoop entity-resolution spark; do
      mkdir -p "modules/$m/target/scala-3.3.7"
      printf 'stub jar %s\n' "$m" >"modules/$m/target/scala-3.3.7/scholarchain-$m-0.1.0.jar"
    done
    ;;
esac
