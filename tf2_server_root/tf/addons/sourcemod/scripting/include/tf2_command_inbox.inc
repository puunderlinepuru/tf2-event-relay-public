#if defined _tf2_command_inbox_included
    #endinput
#endif
#define _tf2_command_inbox_included

#define COMMAND_INBOX_POLL_SECONDS       1.0
#define COMMAND_INBOX_MAX_LINE_BYTES     1024
#define COMMAND_INBOX_MAX_FORMATTED_BYTES 2048
#define COMMAND_INBOX_FIELD_COUNT        5
#define COMMAND_INBOX_MAX_PER_POLL       32

char g_CommandInboxPath[PLATFORM_MAX_PATH];
int g_CommandInboxOffset = 0;
bool g_CommandInboxDiscardingOversize = false;
Handle g_CommandInboxTimer = null;

void CommandInboxConfigure(const char[] configuredPath)
{
    CommandInboxStop();
    g_CommandInboxPath[0] = '\0';
    g_CommandInboxOffset = 0;
    g_CommandInboxDiscardingOversize = false;

    if (configuredPath[0] == '\0')
    {
        LogMessage("[TF2 Event Logger] Command inbox disabled because command_file_path is empty.");
        return;
    }

    GetConfiguredPath(configuredPath, g_CommandInboxPath, sizeof(g_CommandInboxPath));

    // Ensure the file exists, then deliberately ignore everything already in it.
    File touch = OpenFile(g_CommandInboxPath, "a");
    if (touch == null)
    {
        LogError("[TF2 Event Logger] Could not create or open command file: %s", g_CommandInboxPath);
        g_CommandInboxPath[0] = '\0';
        return;
    }
    delete touch;

    int size = FileSize(g_CommandInboxPath);
    if (size < 0)
    {
        LogError("[TF2 Event Logger] Could not determine command file size: %s", g_CommandInboxPath);
        g_CommandInboxPath[0] = '\0';
        return;
    }

    g_CommandInboxOffset = size;
    g_CommandInboxTimer = CreateTimer(
        COMMAND_INBOX_POLL_SECONDS,
        CommandInboxPollTimer,
        _,
        TIMER_REPEAT
    );

    LogMessage(
        "[TF2 Event Logger] Command inbox initialized at byte offset %d: %s",
        g_CommandInboxOffset,
        g_CommandInboxPath
    );
}

void CommandInboxStop()
{
    if (g_CommandInboxTimer != null)
    {
        delete g_CommandInboxTimer;
        g_CommandInboxTimer = null;
    }
}

public Action CommandInboxPollTimer(Handle timer, any data)
{
    if (g_CommandInboxPath[0] == '\0')
    {
        return Plugin_Continue;
    }

    int size = FileSize(g_CommandInboxPath);
    if (size < 0)
    {
        return Plugin_Continue;
    }

    if (size < g_CommandInboxOffset)
    {
        LogMessage("[TF2 Event Logger] Command file was truncated; resuming at byte offset 0.");
        g_CommandInboxOffset = 0;
        g_CommandInboxDiscardingOversize = false;
    }

    if (size == g_CommandInboxOffset)
    {
        return Plugin_Continue;
    }

    File file = OpenFile(g_CommandInboxPath, "r");
    if (file == null)
    {
        LogError("[TF2 Event Logger] Could not open command file for reading: %s", g_CommandInboxPath);
        return Plugin_Continue;
    }

    if (!file.Seek(g_CommandInboxOffset, SEEK_SET))
    {
        LogError("[TF2 Event Logger] Could not seek command file to byte offset %d.", g_CommandInboxOffset);
        delete file;
        return Plugin_Continue;
    }

    int handled = 0;
    char line[COMMAND_INBOX_MAX_LINE_BYTES + 1];

    while (handled < COMMAND_INBOX_MAX_PER_POLL && file.Position < size)
    {
        int lineStart = file.Position;
        if (!file.ReadLine(line, sizeof(line)))
        {
            break;
        }

        int lineEnd = file.Position;
        int length = strlen(line);
        bool complete = length > 0 && (line[length - 1] == '\n' || line[length - 1] == '\r');

        if (g_CommandInboxDiscardingOversize)
        {
            g_CommandInboxOffset = lineEnd;
            if (complete)
            {
                g_CommandInboxDiscardingOversize = false;
            }
            continue;
        }

        if (!complete)
        {
            if (length >= COMMAND_INBOX_MAX_LINE_BYTES)
            {
                LogError(
                    "[TF2 Event Logger] Discarding command line longer than %d bytes at offset %d.",
                    COMMAND_INBOX_MAX_LINE_BYTES,
                    lineStart
                );
                g_CommandInboxOffset = lineEnd;
                g_CommandInboxDiscardingOversize = true;
                continue;
            }

            // The Relay has not finished appending this line. Re-read it on the next poll.
            break;
        }

        while (length > 0 && (line[length - 1] == '\n' || line[length - 1] == '\r'))
        {
            line[--length] = '\0';
        }

        g_CommandInboxOffset = lineEnd;
        handled++;

        if (length > 0)
        {
            CommandInboxHandleLine(line, lineStart);
        }
    }

    delete file;
    return Plugin_Continue;
}

void CommandInboxHandleLine(const char[] line, int lineOffset)
{
    char fields[COMMAND_INBOX_FIELD_COUNT][COMMAND_INBOX_MAX_LINE_BYTES + 1];
    int count = ExplodeString(
        line,
        "\t",
        fields,
        COMMAND_INBOX_FIELD_COUNT,
        COMMAND_INBOX_MAX_LINE_BYTES + 1
    );

    if (count != COMMAND_INBOX_FIELD_COUNT || !StrEqual(fields[0], "1"))
    {
        LogError("[TF2 Event Logger] Invalid command protocol record at offset %d.", lineOffset);
        return;
    }

    if (!CommandInboxIsSafeId(fields[1]))
    {
        LogError("[TF2 Event Logger] Invalid command id at offset %d.", lineOffset);
        return;
    }

    int expiresAt;
    if (!StringToIntEx(fields[2], expiresAt) || expiresAt <= GetTime())
    {
        LogMessage("[TF2 Event Logger] Ignoring expired or invalid command id=%s.", fields[1]);
        return;
    }

    bool printToChat = StrEqual(fields[3], "PrintToChatAll");
    bool printCenterText = StrEqual(fields[3], "PrintCenterTextAll");
    if (!printToChat && !printCenterText)
    {
        LogError("[TF2 Event Logger] Unsupported command '%s' id=%s.", fields[3], fields[1]);
        return;
    }

    char message[COMMAND_INBOX_MAX_LINE_BYTES + 1];
    if (!CommandInboxUnescape(fields[4], message, sizeof(message)) || message[0] == '\0')
    {
        LogError("[TF2 Event Logger] Invalid command payload id=%s.", fields[1]);
        return;
    }

    char formattedMessage[COMMAND_INBOX_MAX_FORMATTED_BYTES + 1];
    if (!CommandInboxEscapeFormatString(message, formattedMessage, sizeof(formattedMessage)))
    {
        LogError("[TF2 Event Logger] Command payload is too long after format escaping id=%s.", fields[1]);
        return;
    }

    if (printToChat)
    {
        PrintToChatAll(formattedMessage);
    }
    else
    {
        PrintCenterTextAll(formattedMessage);
    }
    LogMessage("[TF2 Event Logger] Executed command '%s' id=%s.", fields[3], fields[1]);
}

bool CommandInboxEscapeFormatString(const char[] input, char[] output, int maxlen)
{
    int outputLength = 0;

    for (int i = 0; input[i] != '\0'; i++)
    {
        if (input[i] == '%')
        {
            if (outputLength >= maxlen - 2)
            {
                return false;
            }
            output[outputLength++] = '%';
        }
        else if (outputLength >= maxlen - 1)
        {
            return false;
        }

        output[outputLength++] = input[i];
    }

    output[outputLength] = '\0';
    return true;
}

bool CommandInboxIsSafeId(const char[] id)
{
    int length = strlen(id);
    if (length < 1 || length > 128)
    {
        return false;
    }

    for (int i = 0; i < length; i++)
    {
        if (!IsCharAlpha(id[i]) && !IsCharNumeric(id[i])
            && id[i] != '.' && id[i] != '_' && id[i] != ':' && id[i] != '-')
        {
            return false;
        }
    }
    return true;
}

bool CommandInboxUnescape(const char[] input, char[] output, int maxlen)
{
    int outputLength = 0;

    for (int i = 0; input[i] != '\0'; i++)
    {
        int value = input[i];
        if (value == '\\')
        {
            i++;
            if (input[i] == '\0')
            {
                return false;
            }

            switch (input[i])
            {
                case '\\': value = '\\';
                case 't', 'n': value = ' ';
                case 'r': continue;
                default: return false;
            }
        }

        if (outputLength >= maxlen - 1)
        {
            return false;
        }
        output[outputLength++] = value;
    }

    output[outputLength] = '\0';
    return true;
}
