# spring-xml-json-sql-server-benchmark

Java 21 HTTP benchmark harness for side-by-side comparison of:

- `spring-reactive-xml-json-sql-server` (Spring WebFlux + `r2dbc-mssql`, streaming `Clob`, `encrypt=true`)
- `spring-virtual-xml-json-sql-server` (Spring MVC + Tomcat virtual threads + `mssql-jdbc`, `responseBuffering=adaptive`, `encrypt=true`)
- Platform-thread baseline (`spring-virtual-xml-json-sql-server` started with `--spring.threads.virtual.enabled=false`)

## Build

```powershell
mvn clean package
```

This builds a self-contained executable JAR at `target/spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar`. You can also run `com.example.benchmark.BenchmarkMain` directly from IntelliJ.

## Recommended benchmark workflow

Run **one target service at a time** from its packaged JAR with matched JVM/pool settings so the two services don't compete for CPU or SQL Server:

```powershell
# 1. Start reactive JAR on :8080
java -Xms1g -Xmx1g -jar ..\spring-reactive-xml-json-sql-server\target\spring-reactive-xml-json-sql-server-0.0.1-SNAPSHOT.jar `
  --app.pool.min-idle=8 --app.pool.max-size=32

# Run benchmark against reactive
java -Xmx512m -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --base-url=http://localhost:8080 --label=reactive --concurrency=32 --warmup=5 --duration=15
```

Stop the reactive service, then run the virtual-thread service with the same settings:

```powershell
# 2. Start virtual-thread JAR on :8080
java -Xms1g -Xmx1g -jar ..\spring-virtual-xml-json-sql-server\target\spring-virtual-xml-json-sql-server-0.0.1-SNAPSHOT.jar `
  --app.pool.min-idle=8 --app.pool.max-size=32

# Run benchmark against virtual threads
java -Xmx512m -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --base-url=http://localhost:8080 --label=virtual --concurrency=32 --warmup=5 --duration=15
```

Compare saved JSON reports side by side:

```powershell
java -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --compare results\<reactive>.json results\<virtual>.json
```

## Scenarios

Pass `--scenario=default`, `--scenario=all`, or a comma-separated subset:

- `point-get` — `GET /documents/{id}` (1 KiB XML + 1 KiB JSON)
- `xquery` — `GET /documents/{id}/xml/info`
- `json-value` — `GET /documents/{id}/json/value?path=$.author`
- `stream-get-xml-med`, `stream-get-json-med` — streaming download (`--medium-kb`, default `64` KiB)
- `stream-get-xml-large`, `stream-get-json-large` — streaming download (`--large-kb`, default `512` KiB)
- `stream-put-xml-med`, `stream-put-json-med` — streaming upload (`--medium-kb`, distinct rows per worker)
- `stream-put-xml-large`, `stream-put-json-large` — streaming upload (`--large-kb`, distinct rows per worker)
- `slow-reader-json`, `slow-reader-xml` — raw TCP socket downloads throttled to `--slow-kbps` (default `64` KiB/s) to apply true TCP window backpressure
- `mid-stream-abort-json`, `mid-stream-abort-xml` — reads `--abort-bytes` (default `16384`) of a large stream and closes with `SO_LINGER=0` (TCP RST); `Pool(p/a)` verifies acquired connections return to `0` afterward

## Useful examples

High-concurrency slow-reader backpressure test (128 clients reading 1 MiB JSON at 64 KiB/s):

```powershell
java -Xmx512m -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --base-url=http://localhost:8080 --label=reactive-slow `
  --scenario=slow-reader-json --large-kb=1024 --slow-kbps=64 --concurrency=128 --warmup=2 --duration=20
```

Open-model fixed arrival rate (avoids coordinated omission):

```powershell
java -Xmx512m -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --base-url=http://localhost:8080 --label=reactive-500rps `
  --scenario=point-get,stream-get-json-med --rate=500 --concurrency=64 --warmup=5 --duration=20
```
