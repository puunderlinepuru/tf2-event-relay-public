# TF2 Event Relay

Small Java relay for moving TF2 game event records from multiple JSONL files into RabbitMQ and moving validated, ephemeral commands from RabbitMQ into per-server SourceMod-readable command files.

The relay runs one tailer for each configured log source. The tailers feed a shared bounded queue, and one publisher sends the interleaved records through one RabbitMQ channel. Each newline-terminated JSON line is one complete record. The relay publishes the raw JSON, waits for publisher confirmation, and only then advances that source's local state offset.

## Behavior

- Tails every configured `.jsonl` source simultaneously.
- Ignores a final partial line until it is completed with `\n`.
- Validates each line as JSON before publishing.
- Publishes messages as persistent `application/json`.
- Uses RabbitMQ publisher confirms.
- Writes independent per-source state to one state file after successful publish.
- On startup, resumes each source from its saved offset when possible.
- If a source's state is missing or stale, scans at most its last 10 complete log entries and resumes after the last published `record_id` or line checksum when found.
- On a source's first run, catches up from the first of its recent records by default instead of replaying its entire historical log.
- Optionally consumes commands for multiple named target servers from one RabbitMQ queue.
- Dispatches each JSON command to the target file selected by its `recipient` field.
- Validates and translates commands into a bounded, line-oriented SourceMod protocol.
- Appends translated commands to the target's configurable regular file and acknowledges them only after that file is forced to storage.
- Rejects expired, overlong, malformed, and unsupported commands without requeueing them.

## Build

Requires JDK 17 and Maven.

```bash
cd tf2-event-relay
mvn clean package
```

The runnable jar is:

```text
target/tf2-event-relay-0.4.0.jar
```

## Local RabbitMQ for Testing

The simplest development setup is Docker:

```bash
cd tf2-event-relay
docker compose up -d
```

RabbitMQ AMQP will listen on:

```text
localhost:5672
```

The management UI will listen on:

```text
http://localhost:15672
```

Development credentials from `docker-compose.yml`:

```text
guest / guest
```

Stop the broker:

```bash
docker compose down
```

Remove broker data as well:

```bash
docker compose down -v
```

RabbitMQ's own Java client documentation currently recommends the `com.rabbitmq:amqp-client` Maven dependency, and RabbitMQ's install documentation shows the `rabbitmq:4-management` Docker image for workstation testing.

## Run the Relay

Copy the example config and edit paths if needed:

```bash
cp config/tf2-event-relay.properties.example config/tf2-event-relay.properties
```

The example configuration names `server1` and `server2`. Create their test logs at the configured paths, or change those paths to local files. For a single-source test, use:

```properties
log.sources=server1
log.server1.file=./tf2-events.jsonl
```

Create the test log:

```bash
printf '%s\n' '{"type":"tf2_game_event","srv":"127.0.0.1:27015","time":"2026-07-10T12:00:00.000Z","tick":100,"seq":1,"event_name":"teamplay_round_start","event_data":{}}' > config/tf2-events.jsonl
```

Run:

```bash
java -jar target/tf2-event-relay-0.4.0.jar config/tf2-event-relay.properties
```

The example configures command recipients `server1` and `server2`. Each `command.<id>.file` must identify the same `.dat` file as `command_file_path` in that server's plugin configuration. All recipients share `rabbitmq.command.queue` and `rabbitmq.command.routingKey`; the Relay selects the output file from the JSON `recipient` field.

Append another record:

```bash
printf '%s\n' '{"type":"tf2_game_event","srv":"127.0.0.1:27015","time":"2026-07-10T12:00:01.000Z","tick":101,"seq":2,"event_name":"player_changeclass","event_data":{"userid":7,"class":3}}' >> config/tf2-events.jsonl
```

The relay declares this topology by default:

| Item | Value |
|---|---|
| Exchange | `tf2.events` |
| Exchange type | `topic` |
| Queue | `tf2.events` |
| Routing key | `tf2.events` |

The command topology is separate:

| Item | Example value |
|---|---|
| Exchange | `tf2.commands` |
| Exchange type | `topic` |
| Queue | `tf2.commands` |
| Routing key | `tf2.commands` |

Publish a chat announcement with a short expiry:

```json
{
  "type": "tf2_server_command",
  "version": 1,
  "id": "discord-018f6f5d",
  "recipient": "server1",
  "expires_at": 1784138400,
  "command": "PrintToChatAll",
  "payload": "[Announcement] The server will restart in five minutes."
}
```

`recipient` must match an identifier in `command.targets` and use 1-128 ASCII letters, digits, underscores, or hyphens. The case-sensitive commands `PrintToChatAll` and `PrintCenterTextAll` each accept a nonblank string `payload` containing the complete text to display. The plugin makes percent signs literal, so a payload such as `Stuff is 20% of the thing` is displayed unchanged. `expires_at` is an integer Unix timestamp that must be in the future and no more than `command.maxTtlSeconds` ahead when the Relay receives it. Generate a fresh value when testing; the value above is only structural.

In the management UI, open `Queues and Streams`, select `tf2.events`, and use `Get messages` to inspect test messages.

## Linux Service

Build the jar and install files along these lines:

```bash
sudo useradd --system --home /opt/tf2-event-relay --shell /usr/sbin/nologin tf2relay
sudo mkdir -p /opt/tf2-event-relay /etc/tf2-event-relay /var/lib/tf2-event-relay
sudo cp target/tf2-event-relay-0.4.0.jar /opt/tf2-event-relay/tf2-event-relay.jar
sudo cp config/tf2-event-relay.properties.example /etc/tf2-event-relay/tf2-event-relay.properties
sudo cp deploy/tf2-event-relay.service.example /etc/systemd/system/tf2-event-relay.service
sudo chown -R tf2relay:tf2relay /opt/tf2-event-relay /var/lib/tf2-event-relay
```

Edit `/etc/tf2-event-relay/tf2-event-relay.properties`, then set `state.file` to a path under `/var/lib/tf2-event-relay`. For command relaying, the service account needs write access to every `command.<id>.file`, while each game-server account needs read access to its configured file.

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now tf2-event-relay
sudo systemctl status tf2-event-relay
```

Stop:

```bash
sudo systemctl stop tf2-event-relay
```

## Windows Service

For Windows, run the jar directly for development:

```powershell
java -jar target\tf2-event-relay-0.4.0.jar config\tf2-event-relay.properties
```

For a long-running service, use a standard Java service wrapper such as WinSW or NSSM. The command to wrap is:

```text
java -jar C:\tf2-event-relay\tf2-event-relay.jar C:\tf2-event-relay\tf2-event-relay.properties
```

Keep the state file in a writable service data directory, not beside the jar if that directory is read-only.

The previous single-source `log.file` property must be replaced with `log.sources` and a corresponding `log.<id>.file` property. When exactly one source is configured, the relay can read the previous unqualified state-file fields and writes them back in the new per-source format after the next confirmed publication. A previous single-source state is not assigned automatically when multiple sources are configured because its source would be ambiguous.

The version 0.2 command properties `command.enabled` and `command.file` are replaced by `command.targets` and target-qualified file properties. Version 0.3 target-qualified queue and routing-key properties are replaced by the single `rabbitmq.command.queue` and `rabbitmq.command.routingKey`. An empty or omitted `command.targets` disables command relaying.

## Reliability Notes

This relay is at-least-once. A process crash after RabbitMQ accepts a message but before the relevant source state is written can cause that line to be resent. The AMQP `messageId` uses a record-provided `id` when present and otherwise uses the line's SHA-256 checksum; consumers can use it for deduplication.

The relay does not query RabbitMQ to determine what has already been sent. RabbitMQ queues are not a convenient authoritative source for this purpose, especially once consumers are added. Restart recovery uses the local state file and, when necessary, a bounded scan of recent Event Log records.

Each command path is deliberately ephemeral and best-effort. A command is acknowledged after it is appended to its recipient's file, not after SourceMod executes it. Commands with unknown recipients are rejected without requeueing. Commands already present when a plugin initializes are ignored. A Relay crash after append but before acknowledgement can append a redelivered command twice. When `command.fileMaxBytes` would be exceeded, the Relay truncates that recipient's file before writing the next command; a plugin that has fallen far behind can therefore miss old commands. Expiry limits the usefulness of stale records.
