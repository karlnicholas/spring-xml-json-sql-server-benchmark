# spring-xml-json-sql-server-benchmark

Java 21 HTTP benchmark harness for side-by-side comparison of:

- `spring-reactive-xml-json-sql-server` (Spring WebFlux + `org.mssqllib.r2dbc.mssql:r2dbc-mssql` `1.0.8`, streaming `Clob`, native `XML` + SQL Server 2025 `JSON`, `encrypt=true`)
- `spring-virtual-xml-json-sql-server` (Spring MVC + Tomcat virtual threads + `mssql-jdbc`, `responseBuffering=adaptive`, native `XML` + `JSON`, `encrypt=true`)
- `spring-ior2dbc-xml-json-sql-server` (Spring WebFlux + `io.r2dbc:r2dbc-mssql` `1.0.7.RELEASE`, Netty, streaming `Clob`, `ssl=true`)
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

Stop the virtual-thread service, then optionally run the `io.r2dbc:r2dbc-mssql` service with the same settings:

```powershell
# 3. Start io.r2dbc JAR on :8080
java -Xms1g -Xmx1g -jar ..\spring-ior2dbc-xml-json-sql-server\target\spring-ior2dbc-xml-json-sql-server-0.0.1-SNAPSHOT.jar `
  --app.pool.min-idle=8 --app.pool.max-size=32

# Run benchmark against io.r2dbc
java -Xmx512m -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --base-url=http://localhost:8080 --label=ior2dbc --concurrency=32 --warmup=5 --duration=15
```

Compare saved JSON reports side by side:

```powershell
java -jar target\spring-xml-json-sql-server-benchmark-0.0.1-SNAPSHOT.jar `
  --compare results\<reactive>.json results\<virtual>.json results\<ior2dbc>.json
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

## Benchmark results

### Test environment and settings

- **Date (UTC):** 2026-12-14
- **Database:** Microsoft SQL Server 2025 (RTM) `17.0.1000.7` (X64), native `json` column type, `encrypt=true`, `SqlPassword`
- **Runtime:** Java `21.0.8+12-LTS-250`, Spring Boot `4.1.2`
- **Harness parameters:** `--concurrency=32 --warmup=5 --duration=15 --medium-kb=64 --large-kb=512 --slow-kbps=64 --abort-bytes=16384` (closed-loop max throughput, `baseUrl=http://localhost:8080`)
- **Connection pool:** max `32` connections (`r2dbc-pool` for `reactive` and `ior2dbc`; HikariCP for `virtual`)
- **Saved reports:**
  - `reactive` (`org.mssqllib.r2dbc.mssql:r2dbc-mssql` `1.0.8`): [`results/20261214T212147_reactive_c32.json`](results/20261214T212147_reactive_c32.json) ([CSV](results/20261214T212147_reactive_c32.csv))
  - `virtual` (`com.microsoft.sqlserver:mssql-jdbc` + Tomcat virtual threads): [`results/20261214T211159_virtual_c32.json`](results/20261214T211159_virtual_c32.json) ([CSV](results/20261214T211159_virtual_c32.csv))
  - `ior2dbc` (`io.r2dbc:r2dbc-mssql` `1.0.7.RELEASE`, Netty): [`results/20261214T213705_ior2dbc_c32.json`](results/20261214T213705_ior2dbc_c32.json) ([CSV](results/20261214T213705_ior2dbc_c32.csv))

All three runs completed all 11 scenarios with **0 errors** and **0 leaked connections** (`postRunPoolAcquired = 0`, `postRunPoolPending = 0`).

### Side-by-side summary (`concurrency=32`)

| Scenario | Run | RPS | MiB/s | p50 (ms) | p95 (ms) | p99 (ms) | Peak Heap (MB) | Avg / Peak CPU (%) | GC (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `point-get` | `reactive` | **18,397.0** | **41.61** | **1.64** | **3.32** | **4.71** | **272.0** | 25.1 / 44.0 | 117.0 |
| | `virtual` | 17,914.2 | 40.51 | **1.64** | 3.46 | 5.42 | 327.7 | **18.8 / 35.6** | **75.0** |
| | `ior2dbc` | 16,319.8 | 37.05 | 1.80 | 4.07 | 6.13 | 632.4 | 25.0 / 55.0 | 124.0 |
| `xquery` | `reactive` | 17,646.4 | 0.88 | 1.71 | **3.43** | **4.79** | **272.7** | 22.1 / 27.2 | 88.0 |
| | `virtual` | 17,567.1 | 0.87 | 1.69 | 3.49 | 4.97 | 324.1 | **15.2 / 19.5** | 27.0 |
| | `ior2dbc` | **18,091.0** | **0.90** | **1.60** | 3.80 | 5.44 | 655.8 | 20.9 / 26.0 | **22.0** |
| `json-value` | `reactive` | 22,486.8 | 0.92 | 1.30 | 2.77 | 3.79 | **256.2** | 30.4 / 33.3 | 139.0 |
| | `virtual` | **24,790.5** | **1.02** | **1.20** | **2.47** | **3.34** | 332.4 | **21.3 / 26.8** | 31.0 |
| | `ior2dbc` | 23,645.2 | 0.97 | 1.21 | 2.66 | 3.77 | 660.9 | 30.8 / 33.7 | **30.0** |
| `stream-get-xml-med` (64 KiB) | `reactive` | 2,744.7 | 171.77 | **5.46** | 42.75 | 69.38 | 363.2 | 17.9 / 21.2 | 130.0 |
| | `virtual` | 2,846.1 | 178.12 | 8.53 | 32.34 | 48.13 | **321.9** | 14.5 / **15.5** | **29.0** |
| | `ior2dbc` | **3,059.1** | **191.45** | 8.90 | **26.50** | **38.98** | 661.5 | **13.2** / 19.6 | 73.0 |
| `stream-get-json-med` (64 KiB) | `reactive` | **2,219.2** | **138.88** | **10.22** | 43.84 | 63.01 | 367.4 | 7.9 / **9.4** | 56.0 |
| | `virtual` | 2,190.3 | 137.07 | 11.50 | **41.18** | **58.27** | **333.7** | **6.9** / 9.6 | **10.0** |
| | `ior2dbc` | 1,654.5 | 103.54 | 13.85 | 54.94 | 72.83 | 630.6 | 8.7 / 11.6 | 42.0 |
| `stream-get-xml-large` (512 KiB) | `reactive` | 380.0 | 190.01 | **32.74** | 321.28 | 431.36 | 359.6 | 14.7 / 17.4 | 130.0 |
| | `virtual` | **416.9** | **208.47** | 49.95 | **246.14** | **370.18** | **330.7** | 14.2 / 16.5 | **15.0** |
| | `ior2dbc` | 299.1 | 149.54 | 66.56 | 278.78 | 395.78 | 665.2 | **12.5 / 15.5** | 59.0 |
| `stream-get-json-large` (512 KiB) | `reactive` | 295.9 | 147.93 | 69.76 | 358.40 | **425.47** | 355.7 | **5.3** / 7.2 | 55.0 |
| | `virtual` | **296.6** | **148.28** | **65.12** | **350.46** | 466.18 | **327.2** | 5.7 / **6.9** | **9.0** |
| | `ior2dbc` | 215.8 | 107.89 | 93.18 | 428.03 | 629.76 | 658.7 | 10.4 / 13.6 | 47.0 |
| `stream-put-xml-med` (64 KiB) | `reactive` | 661.1 | 41.37 | 38.43 | 74.43 | 347.39 | 348.2 | 3.2 / 6.0 | 33.0 |
| | `virtual` | 633.3 | 39.63 | **38.17** | **60.03** | 485.12 | **138.2** | **2.1 / 3.8** | **5.0** |
| | `ior2dbc` | **668.7** | **41.85** | 38.24 | 61.76 | **290.56** | 587.1 | 3.2 / 6.3 | 11.0 |
| `stream-put-json-med` (64 KiB) | `reactive` | 879.5 | 55.04 | 30.67 | 55.42 | **71.81** | 364.2 | 3.2 / 4.2 | 24.0 |
| | `virtual` | 895.2 | 56.02 | **27.57** | **50.08** | 217.73 | **113.6** | **2.4 / 3.9** | **8.0** |
| | `ior2dbc` | **940.0** | **58.83** | 28.02 | 53.41 | 77.06 | 659.1 | 4.3 / 6.4 | 14.0 |
| `slow-reader-json` (512 KiB @ 64 KiB/s) | `reactive` | **3.98** | **1.99** | **8,015.87** | **8,048.64** | **8,052.74** | 273.1 | 0.5 / **1.4** | 1.0 |
| | `virtual` | 3.97 | **1.99** | 8,024.06 | 8,060.93 | 8,073.22 | **101.3** | 0.6 / 2.6 | **0.0** |
| | `ior2dbc` | 3.94 | 1.97 | 8,089.60 | 8,159.23 | 8,163.33 | 513.2 | **0.4** / 2.9 | 2.0 |
| `mid-stream-abort-json` (16 KiB + RST) | `reactive` | 290.7 | 4.54 | **58.08** | 390.91 | 488.70 | 369.5 | **3.7 / 5.9** | 45.0 |
| | `virtual` | **295.0** | **4.61** | 105.54 | **142.08** | **174.08** | **111.2** | 5.4 / 6.6 | **30.0** |
| | `ior2dbc` | 213.6 | 3.34 | 97.98 | 492.80 | 611.33 | 640.0 | 9.5 / 11.4 | 48.0 |

### Key observations

- **`reactive` (`org.mssqllib.r2dbc.mssql`) vs `ior2dbc` (`io.r2dbc:r2dbc-mssql`):**
  - `reactive` leads substantially on JSON streaming downloads (`+34%` RPS on 64 KiB, `+37%` RPS and `-32%` p99 on 512 KiB), large XML downloads (`+27%` RPS on 512 KiB), mid-stream JSON aborts (`+36%` RPS at less than half the CPU), and `point-get` (`+13%` RPS).
  - `ior2dbc` uses roughly 1.7x–2.5x higher peak heap across scenarios (513–665 MB vs 256–370 MB for `reactive`).
  - `ior2dbc` slightly edges `reactive` on `stream-get-xml-med` (`+11%` RPS), `stream-put-json-med` (`+7%` RPS), `json-value` (`+5%` RPS), and `xquery` (`+2.5%` RPS). Note that `io.r2dbc:r2dbc-mssql` `1.0.7.RELEASE` does not negotiate SQL Server 2025 `JSONSUPPORT` (so SQL Server down-levels `json_payload` reads to `NVARCHAR(MAX)`) and reads `xml_payload` via `CAST(xml_payload AS NVARCHAR(MAX))`.
- **`reactive` (`r2dbc-mssql`) vs `virtual` (Tomcat virtual threads + `mssql-jdbc`):**
  - Throughput is closely matched across the suite: `reactive` edges `virtual` on `point-get`, `xquery`, `stream-get-json-med`, and `stream-put-xml-med`, while `virtual` edges `reactive` on `json-value`, `stream-get-xml-med`, `stream-get-xml-large`, and `stream-put-json-med`, with near-identical throughput on `stream-get-json-large` and `mid-stream-abort-json`.
  - `virtual` uses lower CPU and fewer/shorter GC pauses across most scenarios and keeps peak heap notably lower on writes, slow readers, and aborts (101–138 MB vs 273–370 MB), with tighter p95/p99 latency on `mid-stream-abort-json` (though `virtual` queued up to 31 pending pool acquisitions during aborts vs 1 for `reactive`). `reactive` posts lower p50 latency on `stream-get-xml-med`, `stream-get-xml-large`, and `mid-stream-abort-json`.
- **Backpressure (`slow-reader-json`):** All three implementations handle 32 throttled readers cleanly at the 64 KiB/s client cap (~3.94–3.98 RPS, ~2.0 MiB/s, < 1% avg CPU) with zero errors and zero connection leaks.
