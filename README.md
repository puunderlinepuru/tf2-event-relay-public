# TF2 Game Server Even Relay System

## Consists of 3 parts:
- **game plugin**
- **relay program** 
- **message hub**

### Game plugin (tf2_server_root)
Consists of 3 files:
- 1,2 - .sp script and .inc library <- need to compile those
- 3 - .cfg config file
writes events of various types (configurable) to `sourcemod/log/[file_name].jsonl` file

**Logs do not get deleted automatically**. Haven't picked a better way that wouldn't opstruct with asynchronous nature of project yet.

### Relay program (relay)
Written in Java, built for JDK 21

Reads configurable amount of .jsonl logs written by the plugins and publishes them to RabbitMQ queue as JSON messages.

### RabbitMQ
Stores the event messages until *something* (webserver, discord bot, other programs) reads them and removes from queue

Queue names are configurable, template rabbitMQ setup is stored in `/relay/docker-compose.yml`

# Sample setup 
*This is how the project was tested in our hosted R.U.N. 1ku servers*

1. 6 servers via relay send events to **"events.queue"** queue
2. Discord bot reads new events in **"events.queue"** queue
3. Read events are split into 3 types:
    - **OnMapStart** - loads map and displays map name in ***"event_data"*** JSON field. Notes ***map*** as being the one played on ***server***.
    - **teamplay_setup_finished** - marks the start of game round and initialization of "*game session*". Writes map name and event tick
    - **teamplay_round_win** - marks the end of round and switch to next stage or victory. JSON field ***"full_round"*** differentiates those - "1" means last stage, "0" means not.
4. Based on these events program has state machine able to track *"game sessions"* for each server.
5. Upon finishing map discord bot queries PSQL database for current WR time for map. Then record is dismissed, updated or added to the database based on the result.
