#!/bin/bash
# Local real-data Spark run (step 3). Heap 8g, local[4].
cd /c/Users/konum/Documents/scholarchain
export MSYS_NO_PATHCONV=1
export SCHOLARCHAIN_RUN_SCOPE=bounded
export SCHOLARCHAIN_GRAPH_WINDOWS=2015-2018,2019-2023,2015-2023
export SCHOLARCHAIN_GRAPH_POLICY_VERSION=graph-policy-v1
export SCHOLARCHAIN_IDENTITY_POLICY_VERSION=identity-policy-v1
export SCHOLARCHAIN_BRIDGE_ALGORITHM=participation-coefficient-v1
export SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE=256
export SCHOLARCHAIN_BRIDGE_RANDOM_SEED=42
export SCHOLARCHAIN_QUERY_MAX_GRAPH_LIMIT=100
export SCHOLARCHAIN_QUERY_MAX_VECTOR_LIMIT=100
export SCHOLARCHAIN_QUERY_MAX_PATH_DEPTH=4
date +%s > .ops/rehearsal/spark-start.txt
CP="$(cat .ops/rehearsal/spark-cp.txt)"
java -Xlog:exceptions=info:file=C:/Users/konum/Documents/scholarchain/.ops/rehearsal/jvm-exc.log -Xmx8g -Dspark.master=local[4] -Dspark.driver.host=localhost -Dspark.ui.enabled=false \
  --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.invoke=ALL-UNNAMED \
  --add-opens=java.base/java.lang.reflect=ALL-UNNAMED --add-opens=java.base/java.io=ALL-UNNAMED \
  --add-opens=java.base/java.net=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
  --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.util.concurrent=ALL-UNNAMED \
  --add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.cs=ALL-UNNAMED --add-opens=java.base/sun.security.action=ALL-UNNAMED \
  --add-opens=java.base/sun.util.calendar=ALL-UNNAMED -Djdk.reflect.useDirectMethodHandle=false \
  -Dio.netty.tryReflectionSetAccessible=true \
  -cp "$CP" .ops/rehearsal/Launcher.java \
  --settings C:/Users/konum/Documents/scholarchain/.ops/rehearsal/settings/n10000.local.json \
  > .ops/rehearsal/spark-run.log 2>&1
echo "exit=$?" >> .ops/rehearsal/spark-run.log
date +%s > .ops/rehearsal/spark-end.txt
