# Java4Shell Demo App

A live playground for the Java4Shell demo app and its virtual patching demo can be created from this Iximiuz Labs playground:  https://labs.iximiuz.com/playgrounds/java4shell-demo-b3269c50 

## 1. Endpoints

```
POST /decode
```

Accepts user provided base64 string attempting to decode it with a vulnerable fuction. Like the `/trigger` endpoint also detects if the vulnerability was exploited.


```
GET /stats
```

Returns runtime snapshot and diagnostic counters. Returns version, JVM info (java_version, pid, uptime_ms), per-endpoint call/rejection/corruption counters, the two warm-up reproduction counts (warmup_trigger_reproductions, warmup_decode_reproductions — both should be non-zero on a vulnerable JVM), sink_warm, and the CPU probe result. Use it to confirm the JIT warm-up actually compiled the vulnerable path without grepping container logs.


```
POST /trigger
```

Returns `reproduced: true` on a vulnerable JVM (running on the required CPU architecture), false otherwise. Triggers the vulnerability with a built-in malformed input.


## 2. Java4Shell Vulnerability Demo

Start the server app:

```sh
docker run -d --name demo-app -p 127.0.0.1:8080:8080 mintoolkit/java4shell-demo-app:latest
```

Optionally check if the vulnerability can be exploited in your environment (you should see `"reproduced": true` in the output json):

```sh
curl -X POST http://127.0.0.1:8080/trigger | jq
```

Send a good base64 string to decode:

```sh
curl http://127.0.0.1:8080/decode -d 'SGVsbG8=' | jq
```

Send an invalid base64 string to decode:

```sh
curl http://127.0.0.1:8080/decode -d '!!!!' | jq
```

Send a malformed base64 string that triggers the vulnerability (you should see `"bug_triggered": true` and `"verdict": "VULNERABLE"` in the output json):

```sh
curl http://127.0.0.1:8080/decode -d 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=' | jq
```

## 3. Demo Virtual Patching for Already Running Java App

Loads the virtual patching Java agent into an already running app (good when you can't to restart the app).

```sh
docker cp patches/java-base64.jar demo-app:/tmp/java-base64.jar
```

```sh
docker exec demo-app java -jar /tmp/java-base64.jar 1
```

Send a malformed base64 string that triggers the vulnerability (you should see `"bug_triggered": false`, `"verdict": "SAFE"` and `"rejected_by": "virtual_patch"` in the output json):

```sh
curl http://127.0.0.1:8080/decode -d 'AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=' | jq
```

## 3. Vulnerability Spec

java4shell.vulnspec.json



