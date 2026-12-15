#pragma once

#include <stddef.h>

struct ts_bridge;

#define TS_ID_SIZE 37
#define TS_CMD_SIZE 24

struct ts_command {
    struct ts_command *next;
    char name[TS_CMD_SIZE];
    char id[TS_ID_SIZE];
    char *value;
};

// One engine thread is the sole consumer. All strings are owned copies.
struct ts_command *ts_take_commands(struct ts_bridge *bridge);
void ts_commands_free(struct ts_command *head);
void ts_emit(struct ts_bridge *bridge, const char *name, const char *id,
             int code, const char *value);
void ts_clear_options(char **options);
int ts_run(struct ts_bridge *bridge, int wake_fd, const char *dir, char **options);
