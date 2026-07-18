#pragma semicolon 1
#pragma newdecls required

#include <sourcemod>
#include <halflife>
#include <tf2>
#include <mapchooser>
#include <nextmap>
#include <tf2_command_inbox>

#define PLUGIN_VERSION "0.6.0"

#define MAX_EVENT_DATA_JSON 4096
#define MAX_RECORD_JSON     8192
#define MAX_JSON_STRING     1024
#define MAX_FIELD_NAME      64

#define EVENT_CONFIG_FILE "configs/tf2_event_logger.cfg"

enum FieldType
{
    Field_String = 0,
    Field_Bool,
    Field_Int,
    Field_Float
};

enum LogFileStatus
{
    under_warning_limit = 0,
    over_warning_limit,
    over_maximum_limit
};

public Plugin myinfo =
{
    name = "TF2 Event Logger",
    author = "Generated",
    description = "Logs selected TF2 game and SourceMod forward events as JSONL.",
    version = PLUGIN_VERSION,
    url = ""
};

ConVar g_CvarEnabled;
ConVar g_CvarSrv;

char g_EventLogPath[PLATFORM_MAX_PATH];
char g_CommandFilePath[PLATFORM_MAX_PATH];
int g_EventLogWarningSizeMb = 80;
int g_EventLogMaxSizeMb = 100;

LogFileStatus g_LogFileStatus = under_warning_limit;

StringMap g_HookedEnabled;
StringMap g_ForwardEnabled;
StringMap g_EventFieldNames;
StringMap g_EventFieldTypes;

int g_Seq = 0;

static const char g_HookedEventNames[][] =
{
    "player_connect",
    "player_connect_client",
    "player_disconnect",
    "player_activate",

    "player_changeclass",
    "tf_game_over",
    "ctf_flag_captured",

    "teamplay_round_selected",
    "teamplay_round_start",
    "teamplay_round_active",

    "teamplay_waiting_begins",
    "teamplay_waiting_ends",
    "teamplay_waiting_abouttoend",

    "teamplay_round_win",
    "teamplay_round_stalemate",

    "teamplay_overtime_begin",
    "teamplay_overtime_end",

    "teamplay_suddendeath_begin",
    "teamplay_suddendeath_end",

    "teamplay_game_over",
    "teamplay_timer_time_added",

    "teamplay_point_startcapture",
    "teamplay_point_captured",
    "teamplay_point_locked",
    "teamplay_point_unlocked",

    "teamplay_capture_broken",
    "teamplay_capture_blocked",

    "teamplay_flag_event",
    "teamplay_teambalanced_player",
    "teamplay_setup_finished",

    "flagstatus_update",
    "escort_progress",
    "escort_recede",

    "player_spawn",
    "player_initial_spawn",
    "player_abandoned_match",

    "mvm_begin_wave",
    "mvm_wave_complete",
    "mvm_mission_complete",
    "mvm_bomb_alarm_triggered",
    "mvm_wave_failed"
};

bool g_HookedEventHooksInstalled[sizeof(g_HookedEventNames)];

static const char g_ForwardEventNames[][] =
{
    "OnMapInit",
    "OnMapStart",
    "OnMapEnd",

    "OnClientConnected",
    "OnClientAuthorized",
    "OnClientPutInServer",
    "OnClientDisconnect",
    "OnClientDisconnect_Post",

    "OnServerEnterHibernation",
    "OnServerExitHibernation",

    "TF2_OnWaitingForPlayersStart",
    "TF2_OnWaitingForPlayersEnd",

    "OnMapVoteStarted"
};

public void OnPluginStart()
{
    g_CvarEnabled = CreateConVar(
        "tf2_event_logger_enabled",
        "1",
        "Enables TF2 event JSONL logging."
    );

    g_CvarSrv = CreateConVar(
        "tf2_event_logger_srv",
        "",
        "Server origin string in IP:PORT form. If empty, the plugin attempts to build it from server cvars."
    );

    AutoExecConfig(true, "tf2_event_logger");

    g_HookedEnabled = new StringMap();
    g_ForwardEnabled = new StringMap();
    g_EventFieldNames = new StringMap();
    g_EventFieldTypes = new StringMap();

    RegisterEventFieldDefinitions();

    /*
        Per the Event Logger Configuration specification:
        - event passing is disabled by default
        - the config file overrides event enablement
        - hooked events are only hooked when enabled by config
        - config is read only at plugin initialization and explicit reload
    */
    SetKnownEventDefaults(false, false);
    LoadEventConfig();
    CheckEventLogFileLimits();
    ApplyHookedEventHooks();
    CommandInboxConfigure(g_CommandFilePath);

    RegAdminCmd(
        "sm_tf2_event_logger_reload",
        Command_ReloadConfig,
        ADMFLAG_CONFIG,
        "Reloads TF2 Event Logger config, event hooks, and command inbox."
    );
}

public void OnPluginEnd()
{
    CommandInboxStop();
    UnhookKnownGameEvents();
}

public Action Command_ReloadConfig(int client, int args)
{
    LoadEventConfig();
    CheckEventLogFileLimits();
    ApplyHookedEventHooks();
    CommandInboxConfigure(g_CommandFilePath);

    ReplyToCommand(client, "[TF2 Event Logger] Configuration reloaded.");
    return Plugin_Handled;
}

/* -------------------------------------------------------------------------- */
/* Forward call events                                                        */
/* -------------------------------------------------------------------------- */

public void OnMapInit(const char[] mapName)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildMapDataJson(data, sizeof(data), mapName, false);
    LogForwardEvent("OnMapInit", data);
}

public void OnMapStart()
{
    char map[PLATFORM_MAX_PATH];
    GetCurrentMap(map, sizeof(map));

    char data[MAX_EVENT_DATA_JSON];
    BuildMapDataJson(data, sizeof(data), map, false);
    LogForwardEvent("OnMapStart", data);
}

public void OnMapEnd()
{
    char map[PLATFORM_MAX_PATH];
    GetCurrentMap(map, sizeof(map));

    char data[MAX_EVENT_DATA_JSON];
    BuildMapDataJson(data, sizeof(data), map, true);
    LogForwardEvent("OnMapEnd", data);
}

public void OnClientConnected(int client)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildClientDataJson(data, sizeof(data), client, "", false, true);
    LogForwardEvent("OnClientConnected", data);
}

public void OnClientAuthorized(int client, const char[] auth)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildClientDataJson(data, sizeof(data), client, auth, true, true);
    LogForwardEvent("OnClientAuthorized", data);
}

public void OnClientPutInServer(int client)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildClientDataJson(data, sizeof(data), client, "", false, true);
    LogForwardEvent("OnClientPutInServer", data);
}

public void OnClientDisconnect(int client)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildClientDataJson(data, sizeof(data), client, "", false, true);
    LogForwardEvent("OnClientDisconnect", data);
}

public void OnClientDisconnect_Post(int client)
{
    char data[MAX_EVENT_DATA_JSON];
    BuildClientIndexOnlyJson(data, sizeof(data), client);
    LogForwardEvent("OnClientDisconnect_Post", data);
}

public void OnServerEnterHibernation()
{
    LogForwardEvent("OnServerEnterHibernation", "{}");
}

public void OnServerExitHibernation()
{
    LogForwardEvent("OnServerExitHibernation", "{}");
}

public void TF2_OnWaitingForPlayersStart()
{
    LogForwardEvent("TF2_OnWaitingForPlayersStart", "{}");
}

public void TF2_OnWaitingForPlayersEnd()
{
    LogForwardEvent("TF2_OnWaitingForPlayersEnd", "{}");
}

public void OnMapVoteStarted()
{
    char map[PLATFORM_MAX_PATH];
    GetCurrentMap(map, sizeof(map));

    char data[MAX_EVENT_DATA_JSON];
    BuildMapDataJson(data, sizeof(data), map, true);
    LogForwardEvent("OnMapVoteStarted", data);
}

/* -------------------------------------------------------------------------- */
/* Hooked game events                                                         */
/* -------------------------------------------------------------------------- */

public void OnHookedEvent(Event event, const char[] name, bool dontBroadcast)
{
    if (!g_CvarEnabled.BoolValue)
    {
        return;
    }

    char eventData[MAX_EVENT_DATA_JSON];
    BuildHookedEventDataJson(event, name, eventData, sizeof(eventData));

    LogRecord(name, eventData);
}

void ApplyHookedEventHooks()
{
    for (int i = 0; i < sizeof(g_HookedEventNames); i++)
    {
        bool shouldBeHooked = IsEnabled(g_HookedEnabled, g_HookedEventNames[i]);

        if (shouldBeHooked)
        {
            if (!g_HookedEventHooksInstalled[i])
            {
                if (HookEventEx(g_HookedEventNames[i], OnHookedEvent, EventHookMode_Post))
                {
                    g_HookedEventHooksInstalled[i] = true;
                }
                else
                {
                    LogError("[TF2 Event Logger] Failed to hook event: %s", g_HookedEventNames[i]);
                }
            }
        }
        else if (g_HookedEventHooksInstalled[i])
        {
            UnhookEvent(g_HookedEventNames[i], OnHookedEvent, EventHookMode_Post);
            g_HookedEventHooksInstalled[i] = false;
        }
    }
}

void UnhookKnownGameEvents()
{
    for (int i = 0; i < sizeof(g_HookedEventNames); i++)
    {
        if (g_HookedEventHooksInstalled[i])
        {
            UnhookEvent(g_HookedEventNames[i], OnHookedEvent, EventHookMode_Post);
            g_HookedEventHooksInstalled[i] = false;
        }
    }
}

/* -------------------------------------------------------------------------- */
/* Config loading                                                             */
/* -------------------------------------------------------------------------- */

void LoadEventConfig()
{
    char configPath[PLATFORM_MAX_PATH];
    BuildPath(Path_SM, configPath, sizeof(configPath), "%s", EVENT_CONFIG_FILE);

    /*
        Always reset to disabled before reading config.
        This prevents removed config keys from remaining enabled after explicit reload.
    */
    SetKnownEventDefaults(false, false);
    g_EventLogPath[0] = '\0';
    g_CommandFilePath[0] = '\0';
    g_EventLogWarningSizeMb = 80;
    g_EventLogMaxSizeMb = 100;

    KeyValues kv = new KeyValues("TF2EventLogger");

    if (!kv.ImportFromFile(configPath))
    {
        LogError("[TF2 Event Logger] Could not load event config: %s", configPath);
        delete kv;
        return;
    }

    bool defaultHooked = false;
    bool defaultForward = false;

    kv.GetString("event_log_path", g_EventLogPath, sizeof(g_EventLogPath), "");
    kv.GetString("command_file_path", g_CommandFilePath, sizeof(g_CommandFilePath), "");
    g_EventLogWarningSizeMb = kv.GetNum("event_log_warning_size_mb", 80);
    g_EventLogMaxSizeMb = kv.GetNum("event_log_max_size_mb", 100);

    if (g_EventLogPath[0] == '\0')
    {
        LogError("[TF2 Event Logger] Event config does not specify a non-empty event_log_path: %s", configPath);
    }
    else
    {
        LogMessage("[TF2 Event Logger] Configuration event_log_path: %s", g_EventLogPath);
    }

    if (g_CommandFilePath[0] == '\0')
    {
        LogMessage("[TF2 Event Logger] Event config does not specify command_file_path; command inbox is disabled.");
    }
    else
    {
        LogMessage("[TF2 Event Logger] Configuration command_file_path: %s", g_CommandFilePath);
    }

    if (g_EventLogWarningSizeMb < 0 || g_EventLogMaxSizeMb < 0
        || g_EventLogWarningSizeMb > g_EventLogMaxSizeMb)
    {
        LogError(
            "[TF2 Event Logger] Invalid event log size limits; using warning=80 MiB and maximum=100 MiB."
        );
        g_EventLogWarningSizeMb = 80;
        g_EventLogMaxSizeMb = 100;
    }

    if (kv.JumpToKey("defaults"))
    {
        defaultHooked = kv.GetNum("hooked_events", 0) != 0;
        defaultForward = kv.GetNum("forward_call_events", 0) != 0;
        kv.GoBack();
    }

    for (int i = 0; i < sizeof(g_HookedEventNames); i++)
    {
        bool enabled = ReadEventEnabled(
            kv,
            "hooked_events",
            g_HookedEventNames[i],
            defaultHooked
        );

        g_HookedEnabled.SetValue(g_HookedEventNames[i], enabled ? 1 : 0);
    }

    for (int i = 0; i < sizeof(g_ForwardEventNames); i++)
    {
        bool enabled = ReadEventEnabled(
            kv,
            "forward_call_events",
            g_ForwardEventNames[i],
            defaultForward
        );

        g_ForwardEnabled.SetValue(g_ForwardEventNames[i], enabled ? 1 : 0);
    }

    delete kv;

    LogMessage("[TF2 Event Logger] Loaded event config: %s", configPath);
}

bool ReadEventEnabled(KeyValues kv, const char[] section, const char[] eventName, bool defaultValue)
{
    bool enabled = defaultValue;

    if (kv.JumpToKey(section))
    {
        enabled = kv.GetNum(eventName, defaultValue ? 1 : 0) != 0;
        kv.GoBack();
    }

    return enabled;
}

void SetKnownEventDefaults(bool hookedDefault, bool forwardDefault)
{
    for (int i = 0; i < sizeof(g_HookedEventNames); i++)
    {
        g_HookedEnabled.SetValue(g_HookedEventNames[i], hookedDefault ? 1 : 0);
    }

    for (int i = 0; i < sizeof(g_ForwardEventNames); i++)
    {
        g_ForwardEnabled.SetValue(g_ForwardEventNames[i], forwardDefault ? 1 : 0);
    }
}

bool IsEnabled(StringMap map, const char[] eventName)
{
    int enabled = 0;

    if (!map.GetValue(eventName, enabled))
    {
        return false;
    }

    return enabled != 0;
}

/* -------------------------------------------------------------------------- */
/* Log Record creation                                                        */
/* -------------------------------------------------------------------------- */

void LogForwardEvent(const char[] eventName, const char[] eventData)
{
    if (!g_CvarEnabled.BoolValue)
    {
        return;
    }

    if (!IsEnabled(g_ForwardEnabled, eventName))
    {
        return;
    }

    LogRecord(eventName, eventData);
}

void LogRecord(const char[] eventName, const char[] eventData)
{
    char srv[128];
    char srvEsc[256];
    GetServerOrigin(srv, sizeof(srv));
    JsonEscape(srv, srvEsc, sizeof(srvEsc));

    char eventNameEsc[128];
    JsonEscape(eventName, eventNameEsc, sizeof(eventNameEsc));

    char timestamp[40];
    BuildUtcTimestamp(timestamp, sizeof(timestamp));

    char safeEventData[MAX_EVENT_DATA_JSON];

    if (eventData[0] == '{')
    {
        strcopy(safeEventData, sizeof(safeEventData), eventData);
    }
    else
    {
        strcopy(safeEventData, sizeof(safeEventData), "{}");
    }

    int seq = ++g_Seq;
    int tick = GetGameTickCount();

    char record[MAX_RECORD_JSON];
    Format(
        record,
        sizeof(record),
        "{\"type\":\"tf2_game_event\",\"srv\":\"%s\",\"time\":\"%s\",\"tick\":%d,\"seq\":%d,\"event_name\":\"%s\",\"event_data\":%s}",
        srvEsc,
        timestamp,
        tick,
        seq,
        eventNameEsc,
        safeEventData
    );

    WriteLogLine(record);
}

void WriteLogLine(const char[] record)
{
    if (g_EventLogPath[0] == '\0')
    {
        return;
    }

    char logPath[PLATFORM_MAX_PATH];
    GetConfiguredPath(g_EventLogPath, logPath, sizeof(logPath));

    CheckEventLogFileLimits();

    if (g_LogFileStatus == over_maximum_limit)
    {
        return;
    }

    File file = OpenFile(logPath, "a");

    if (file == null)
    {
        LogError("[TF2 Event Logger] Could not open log file for append: %s", logPath);
        return;
    }

    file.WriteLine("%s", record);
    delete file;
}

void CheckEventLogFileLimits()
{
    if (g_EventLogPath[0] == '\0')
    {
        return;
    }

    char logPath[PLATFORM_MAX_PATH];
    GetConfiguredPath(g_EventLogPath, logPath, sizeof(logPath));

    int logFileSize = FileSize(logPath);

    if (logFileSize < 0)
    {
        return;
    }

    int warningLimitBytes = g_EventLogWarningSizeMb * 1024 * 1024;
    int maximumLimitBytes = g_EventLogMaxSizeMb * 1024 * 1024;

    // LogMessage("[TF2 Event Logger] LOGFILE %d / %d / %d", logFileSize, warningLimitBytes, maximumLimitBytes);

    if (g_LogFileStatus != over_maximum_limit)
    {
        if (logFileSize > maximumLimitBytes)
        {
            g_LogFileStatus = over_maximum_limit;

            LogError(
                "[TF2 Event Logger] ERROR: Event log exceeds the maximum size of %d MiB. New event records will not be written: %s",
                g_EventLogMaxSizeMb,
                logPath
                );

            return;
        }
    }

    if (g_LogFileStatus == under_warning_limit)
    {
        if (logFileSize > warningLimitBytes)
        {
            g_LogFileStatus = over_warning_limit;

            LogMessage(
                "[TF2 Event Logger] WARNING: Event log exceeds the warning size of %d MiB: %s",
                g_EventLogWarningSizeMb,
                logPath
            );

            return;
        }
    }
}

/* -------------------------------------------------------------------------- */
/* event_data builders                                                        */
/* -------------------------------------------------------------------------- */

void BuildHookedEventDataJson(Event event, const char[] eventName, char[] output, int maxlen)
{
    strcopy(output, maxlen, "{");

    ArrayList names = null;
    ArrayList types = null;

    if (!g_EventFieldNames.GetValue(eventName, names) || !g_EventFieldTypes.GetValue(eventName, types))
    {
        StrCat(output, maxlen, "}");
        return;
    }

    bool first = true;

    int count = names.Length;

    for (int i = 0; i < count; i++)
    {
        char fieldName[MAX_FIELD_NAME];
        names.GetString(i, fieldName, sizeof(fieldName));

        FieldType fieldType = view_as<FieldType>(types.Get(i));

        switch (fieldType)
        {
            case Field_String:
            {
                char value[MAX_JSON_STRING];
                event.GetString(fieldName, value, sizeof(value), "");
                JsonAddString(output, maxlen, first, fieldName, value);
            }

            case Field_Bool:
            {
                bool value = event.GetBool(fieldName, false);
                JsonAddBool(output, maxlen, first, fieldName, value);
            }

            case Field_Int:
            {
                int value = event.GetInt(fieldName, 0);
                JsonAddInt(output, maxlen, first, fieldName, value);

                if (StrEqual(fieldName, "userid"))
                {
                    AddClientAuthIdForUserId(output, maxlen, first, value);
                }
            }

            case Field_Float:
            {
                float value = event.GetFloat(fieldName, 0.0);
                JsonAddFloat(output, maxlen, first, fieldName, value);
            }
        }
    }

    StrCat(output, maxlen, "}");
}

void AddClientAuthIdForUserId(char[] output, int maxlen, bool &first, int userid)
{
    int client = GetClientOfUserId(userid);

    if (client <= 0 || client > MaxClients || !IsClientConnected(client))
    {
        return;
    }

    char auth[64];

    if (GetClientAuthId(client, AuthId_SteamID64, auth, sizeof(auth), false))
    {
        JsonAddString(output, maxlen, first, "auth", auth);
    }
}

void BuildMapDataJson(char[] output, int maxlen, const char[] mapName, bool includeNextMap)
{
    strcopy(output, maxlen, "{");

    bool first = true;

    JsonAddString(output, maxlen, first, "map", mapName);

    if (includeNextMap)
    {
        char nextMap[PLATFORM_MAX_PATH];
        bool nextMapSet = false;

        if (LibraryExists("nextmap"))
        {
            nextMapSet = GetNextMap(nextMap, sizeof(nextMap));
        }

        JsonAddBool(output, maxlen, first, "next_map_set", nextMapSet);

        if (nextMapSet)
        {
            JsonAddString(output, maxlen, first, "next_map", nextMap);
        }
    }

    StrCat(output, maxlen, "}");
}

void BuildClientDataJson(
    char[] output,
    int maxlen,
    int client,
    const char[] authOverride,
    bool hasAuthOverride,
    bool readLiveClientData
)
{
    strcopy(output, maxlen, "{");

    bool first = true;

    JsonAddInt(output, maxlen, first, "client", client);

    bool validClient = client > 0 && client <= MaxClients;
    bool connected = false;
    bool inGame = false;
    bool bot = false;
    int userid = 0;

    char name[MAX_NAME_LENGTH];
    char auth[64];

    bool hasName = false;
    bool hasAuth = false;

    if (validClient && readLiveClientData && IsClientConnected(client))
    {
        connected = true;
        inGame = IsClientInGame(client);
        userid = GetClientUserId(client);
        bot = IsFakeClient(client);

        hasName = GetClientName(client, name, sizeof(name));
        hasAuth = GetClientAuthId(client, AuthId_SteamID64, auth, sizeof(auth), false);
    }

    if (hasAuthOverride)
    {
        strcopy(auth, sizeof(auth), authOverride);
        hasAuth = true;
    }

    JsonAddBool(output, maxlen, first, "connected", connected);
    JsonAddBool(output, maxlen, first, "in_game", inGame);
    JsonAddInt(output, maxlen, first, "userid", userid);
    JsonAddBool(output, maxlen, first, "bot", bot);

    if (hasName)
    {
        JsonAddString(output, maxlen, first, "name", name);
    }

    if (hasAuth)
    {
        JsonAddString(output, maxlen, first, "auth", auth);
    }

    StrCat(output, maxlen, "}");
}

void BuildClientIndexOnlyJson(char[] output, int maxlen, int client)
{
    strcopy(output, maxlen, "{");

    bool first = true;
    JsonAddInt(output, maxlen, first, "client", client);

    StrCat(output, maxlen, "}");
}

/* -------------------------------------------------------------------------- */
/* Event field definitions                                                    */
/* -------------------------------------------------------------------------- */

void RegisterEventFieldDefinitions()
{
    AddStringField("player_connect", "name");
    AddIntField("player_connect", "index");
    AddIntField("player_connect", "userid");
    AddStringField("player_connect", "networkid");
    AddStringField("player_connect", "address");
    AddIntField("player_connect", "bot");

    AddStringField("player_connect_client", "name");
    AddIntField("player_connect_client", "index");
    AddIntField("player_connect_client", "userid");
    AddStringField("player_connect_client", "networkid");
    AddIntField("player_connect_client", "bot");

    AddIntField("player_disconnect", "userid");
    AddStringField("player_disconnect", "reason");
    AddStringField("player_disconnect", "name");
    AddStringField("player_disconnect", "networkid");
    AddIntField("player_disconnect", "bot");

    AddIntField("player_activate", "userid");

    AddIntField("player_changeclass", "userid");
    AddIntField("player_changeclass", "class");

    AddStringField("tf_game_over", "reason");

    AddIntField("ctf_flag_captured", "capping_team");
    AddIntField("ctf_flag_captured", "capping_team_score");

    AddStringField("teamplay_round_selected", "round");

    AddBoolField("teamplay_round_start", "full_reset");

    AddIntField("teamplay_round_win", "team");
    AddIntField("teamplay_round_win", "winreason");
    AddIntField("teamplay_round_win", "flagcaplimit");
    AddIntField("teamplay_round_win", "full_round");
    AddFloatField("teamplay_round_win", "round_time");
    AddIntField("teamplay_round_win", "losing_team_num_caps");
    AddIntField("teamplay_round_win", "was_sudden_death");

    AddIntField("teamplay_round_stalemate", "reason");

    AddStringField("teamplay_game_over", "reason");

    AddIntField("teamplay_timer_time_added", "timer");
    AddIntField("teamplay_timer_time_added", "seconds_added");

    AddIntField("teamplay_point_startcapture", "cp");
    AddStringField("teamplay_point_startcapture", "cpname");
    AddIntField("teamplay_point_startcapture", "team");
    AddIntField("teamplay_point_startcapture", "capteam");
    AddStringField("teamplay_point_startcapture", "cappers");
    AddFloatField("teamplay_point_startcapture", "captime");

    AddIntField("teamplay_point_captured", "cp");
    AddStringField("teamplay_point_captured", "cpname");
    AddIntField("teamplay_point_captured", "team");
    AddStringField("teamplay_point_captured", "cappers");

    AddIntField("teamplay_point_locked", "cp");
    AddStringField("teamplay_point_locked", "cpname");
    AddIntField("teamplay_point_locked", "team");

    AddIntField("teamplay_point_unlocked", "cp");
    AddStringField("teamplay_point_unlocked", "cpname");
    AddIntField("teamplay_point_unlocked", "team");

    AddIntField("teamplay_capture_broken", "cp");
    AddStringField("teamplay_capture_broken", "cpname");
    AddFloatField("teamplay_capture_broken", "time_remaining");

    AddIntField("teamplay_capture_blocked", "cp");
    AddStringField("teamplay_capture_blocked", "cpname");
    AddIntField("teamplay_capture_blocked", "blocker");
    AddIntField("teamplay_capture_blocked", "victim");

    AddIntField("teamplay_flag_event", "player");
    AddIntField("teamplay_flag_event", "carrier");
    AddIntField("teamplay_flag_event", "eventtype");
    AddIntField("teamplay_flag_event", "home");
    AddIntField("teamplay_flag_event", "team");

    AddIntField("teamplay_teambalanced_player", "player");
    AddIntField("teamplay_teambalanced_player", "team");

    AddIntField("flagstatus_update", "userid");
    AddIntField("flagstatus_update", "entindex");

    AddIntField("escort_progress", "team");
    AddFloatField("escort_progress", "progress");
    AddBoolField("escort_progress", "reset");

    AddIntField("escort_recede", "team");
    AddFloatField("escort_recede", "recedetime");

    AddIntField("player_spawn", "userid");
    AddIntField("player_spawn", "team");
    AddIntField("player_spawn", "class");

    AddIntField("mvm_begin_wave", "wave_index");
    AddIntField("mvm_begin_wave", "max_waves");
    AddIntField("mvm_begin_wave", "advanced");

    AddBoolField("mvm_wave_complete", "advanced");

    AddStringField("mvm_mission_complete", "mission");

    AddIntField("player_initial_spawn", "index");

    AddBoolField("player_abandoned_match", "game_over");
}

void AddStringField(const char[] eventName, const char[] fieldName)
{
    AddEventField(eventName, fieldName, Field_String);
}

void AddBoolField(const char[] eventName, const char[] fieldName)
{
    AddEventField(eventName, fieldName, Field_Bool);
}

void AddIntField(const char[] eventName, const char[] fieldName)
{
    AddEventField(eventName, fieldName, Field_Int);
}

void AddFloatField(const char[] eventName, const char[] fieldName)
{
    AddEventField(eventName, fieldName, Field_Float);
}

void AddEventField(const char[] eventName, const char[] fieldName, FieldType fieldType)
{
    ArrayList names = null;
    ArrayList types = null;

    if (!g_EventFieldNames.GetValue(eventName, names))
    {
        names = new ArrayList(ByteCountToCells(MAX_FIELD_NAME));
        types = new ArrayList();

        g_EventFieldNames.SetValue(eventName, names);
        g_EventFieldTypes.SetValue(eventName, types);
    }
    else
    {
        g_EventFieldTypes.GetValue(eventName, types);
    }

    names.PushString(fieldName);
    types.Push(view_as<int>(fieldType));
}

/* -------------------------------------------------------------------------- */
/* JSON helpers                                                               */
/* -------------------------------------------------------------------------- */

void JsonAddString(char[] output, int maxlen, bool &first, const char[] key, const char[] value)
{
    JsonAddSeparator(output, maxlen, first);

    char keyEsc[128];
    char valueEsc[MAX_JSON_STRING * 2];

    JsonEscape(key, keyEsc, sizeof(keyEsc));
    JsonEscape(value, valueEsc, sizeof(valueEsc));

    StrCat(output, maxlen, "\"");
    StrCat(output, maxlen, keyEsc);
    StrCat(output, maxlen, "\":\"");
    StrCat(output, maxlen, valueEsc);
    StrCat(output, maxlen, "\"");
}

void JsonAddBool(char[] output, int maxlen, bool &first, const char[] key, bool value)
{
    JsonAddSeparator(output, maxlen, first);

    char keyEsc[128];
    JsonEscape(key, keyEsc, sizeof(keyEsc));

    StrCat(output, maxlen, "\"");
    StrCat(output, maxlen, keyEsc);
    StrCat(output, maxlen, "\":");
    StrCat(output, maxlen, value ? "true" : "false");
}

void JsonAddInt(char[] output, int maxlen, bool &first, const char[] key, int value)
{
    JsonAddSeparator(output, maxlen, first);

    char keyEsc[128];
    JsonEscape(key, keyEsc, sizeof(keyEsc));

    char valueText[32];
    IntToString(value, valueText, sizeof(valueText));

    StrCat(output, maxlen, "\"");
    StrCat(output, maxlen, keyEsc);
    StrCat(output, maxlen, "\":");
    StrCat(output, maxlen, valueText);
}

void JsonAddFloat(char[] output, int maxlen, bool &first, const char[] key, float value)
{
    JsonAddSeparator(output, maxlen, first);

    char keyEsc[128];
    JsonEscape(key, keyEsc, sizeof(keyEsc));

    char valueText[64];
    Format(valueText, sizeof(valueText), "%.6f", value);

    StrCat(output, maxlen, "\"");
    StrCat(output, maxlen, keyEsc);
    StrCat(output, maxlen, "\":");
    StrCat(output, maxlen, valueText);
}

void JsonAddSeparator(char[] output, int maxlen, bool &first)
{
    if (!first)
    {
        StrCat(output, maxlen, ",");
    }

    first = false;
}

void JsonEscape(const char[] input, char[] output, int maxlen)
{
    output[0] = '\0';

    char piece[8];

    for (int i = 0; input[i] != '\0'; i++)
    {
        int c = input[i];

        switch (c)
        {
            case '"':
            {
                StrCat(output, maxlen, "\\\"");
            }

            case '\\':
            {
                StrCat(output, maxlen, "\\\\");
            }

            case '\n':
            {
                StrCat(output, maxlen, "\\n");
            }

            case '\r':
            {
                StrCat(output, maxlen, "\\r");
            }

            case '\t':
            {
                StrCat(output, maxlen, "\\t");
            }

            default:
            {
                if (c >= 0 && c < 32)
                {
                    Format(piece, sizeof(piece), "\\u%04x", c);
                    StrCat(output, maxlen, piece);
                }
                else
                {
                    int len = strlen(output);

                    if (len < maxlen - 1)
                    {
                        output[len] = input[i];
                        output[len + 1] = '\0';
                    }
                }
            }
        }
    }
}

/* -------------------------------------------------------------------------- */
/* Misc helpers                                                               */
/* -------------------------------------------------------------------------- */

void GetConfiguredPath(const char[] configured, char[] output, int maxlen)
{
    if (IsAbsolutePath(configured))
    {
        strcopy(output, maxlen, configured);
        return;
    }

    BuildPath(Path_SM, output, maxlen, "%s", configured);
}

bool IsAbsolutePath(const char[] path)
{
    if (path[0] == '/' || path[0] == '\\')
    {
        return true;
    }

    if (path[0] != '\0' && path[1] == ':')
    {
        return true;
    }

    return false;
}

void GetServerOrigin(char[] output, int maxlen)
{
    g_CvarSrv.GetString(output, maxlen);

    if (output[0] != '\0')
    {
        return;
    }

    char ip[64] = "";
    int port = 0;

    ConVar ipCvar = FindConVar("ip");

    if (ipCvar != null)
    {
        ipCvar.GetString(ip, sizeof(ip));
    }

    ConVar portCvar = FindConVar("hostport");

    if (portCvar != null)
    {
        port = portCvar.IntValue;
    }

    if (ip[0] == '\0' || StrEqual(ip, "0.0.0.0"))
    {
        ConVar hostIpCvar = FindConVar("hostip");

        if (hostIpCvar != null)
        {
            int hostip = hostIpCvar.IntValue;

            int a = (hostip >> 24) & 0xFF;
            int b = (hostip >> 16) & 0xFF;
            int c = (hostip >> 8) & 0xFF;
            int d = hostip & 0xFF;

            Format(ip, sizeof(ip), "%d.%d.%d.%d", a, b, c, d);
        }
    }

    if (ip[0] == '\0')
    {
        strcopy(ip, sizeof(ip), "0.0.0.0");
    }

    Format(output, maxlen, "%s:%d", ip, port);
}

void BuildUtcTimestamp(char[] output, int maxlen)
{
    /*
        Base SourceMod exposes wall-clock time as a Unix timestamp in seconds.
        The emitted RFC 3339 value therefore contains seconds precision.
    */

    int stamp = GetTime();

    int days = stamp / 86400;
    int seconds = stamp % 86400;

    int hour = seconds / 3600;
    seconds %= 3600;

    int minute = seconds / 60;
    int second = seconds % 60;

    int year = 1970;

    for (;;)
    {
        int yearDays = IsLeapYear(year) ? 366 : 365;

        if (days < yearDays)
        {
            break;
        }

        days -= yearDays;
        year++;
    }

    int month = 1;

    for (;;)
    {
        int monthDays = DaysInMonth(year, month);

        if (days < monthDays)
        {
            break;
        }

        days -= monthDays;
        month++;
    }

    int day = days + 1;

    Format(
        output,
        maxlen,
        "%04d-%02d-%02dT%02d:%02d:%02dZ",
        year,
        month,
        day,
        hour,
        minute,
        second
    );
}

bool IsLeapYear(int year)
{
    if (year % 400 == 0)
    {
        return true;
    }

    if (year % 100 == 0)
    {
        return false;
    }

    return year % 4 == 0;
}

int DaysInMonth(int year, int month)
{
    switch (month)
    {
        case 1: return 31;
        case 2: return IsLeapYear(year) ? 29 : 28;
        case 3: return 31;
        case 4: return 30;
        case 5: return 31;
        case 6: return 30;
        case 7: return 31;
        case 8: return 31;
        case 9: return 30;
        case 10: return 31;
        case 11: return 30;
        case 12: return 31;
    }

    return 30;
}
