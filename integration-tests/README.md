# Integration tests

Reserved for cross-module tests using the mock bank and synthetic bank scripts. Keep tests of individual modules with their owning module.

## Component 8 workload

`SnapshotKafkaLoad` runs the real BCR dispatcher, sampling reservations, Redis receipt consumer, and optional disk spool with synthetic projections. Start Kafka, Redis, PostgreSQL, MinIO, and Kafka-enabled Snapshot Service first. Give the benchmark its own bucket, consumer groups, and Redis namespace. Use 3 or 48 observed partitions and configure the driver for that actual partition count. Use separate spools and phase names between runs. A second process can replay an existing spool using its original phase name and a rate and duration of zero.

```sh
./mvnw -pl bank-connectivity-runtime -am -DskipTests package
driver_dir=$(mktemp -d)
unzip -q bank-connectivity-runtime/target/bank-connectivity-runtime-0.1.0-SNAPSHOT.jar -d "$driver_dir"
driver_cp="bank-connectivity-runtime/target/test-classes:$driver_dir/BOOT-INF/classes:$driver_dir/BOOT-INF/lib/*"
java -cp "$driver_cp" local.bankscriptrepair.bcr.supervision.SnapshotKafkaLoad \
  drive 127.0.0.1:19092 16380 bench-normal 17.5 30 3 false "$driver_dir/spool" 2
```

The `drive` arguments are Kafka bootstrap address, Redis port, phase name, events per second, active seconds, observed partitions, skew on/off, spool directory, drain seconds, and an optional private Kafka client properties file. Each seven-event block generates five potential sampled successes and two failures. The uniform case cycles a deterministic permutation of 15,000 synthetic banks before moving to the next operation. At 17.5 events/s for an hour the model generates 45,000 potential successes and 18,000 failures. The 4× case uses 70 events/s. Skew routes approximately 80% of attempts to partition zero by selecting banks that hash there.

Use `lag <bootstrap> <ingestion-group> <partitions>` to sample Kafka high-water offsets and committed lag every two seconds. Record input rate and discards from `LOAD_RESULT`. Match observations by their benchmark phase in `artifact_revision`. Compare `snapshot_outbox.sent_at` with each observation timestamp for delivery latency. For recovery, measure from consumer resumption or from spool replay startup to the last outbox acknowledgment. Record Kafka, PostgreSQL, MinIO, Redis, and JVM resources on the same clock and collect spool bytes and files. Use independent intervals for steady state and fault injection.
