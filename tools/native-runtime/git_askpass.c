#define _GNU_SOURCE

#include <ctype.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

/*
 * Minimal GIT_ASKPASS helper for WMobileAgent.
 *
 * Git invokes this program with a prompt such as:
 *   Username for 'https://github.com':
 *   Password for 'https://user@github.com':
 *
 * Credentials are written by the app to a short-lived private file whose path
 * is passed through WMOBILE_GIT_ASKPASS_FILE. Multiple host entries are allowed:
 *
 *   WMGIT1
 *   entry
 *   scheme=https
 *   host=github.com
 *   port=443
 *   username=alice
 *   password=token
 *   end
 *
 * The helper only answers when the prompt URL's exact scheme/host/port matches
 * an entry. It never logs or writes credentials.
 */

#define MAX_BUFFER 262144
#define MAX_ENTRIES 32
#define MAX_FIELD 4096

typedef struct {
    char *scheme;
    char *host;
    char *port;
    char *username;
    char *password;
} Entry;

static void lowercase(char *s) {
    for (; *s; ++s) {
        *s = (char)tolower((unsigned char)*s);
    }
}

static char *trim_cr(char *line) {
    size_t len = strlen(line);
    if (len > 0 && line[len - 1] == '\r') {
        line[len - 1] = '\0';
    }
    return line;
}

static int parse_port(const char *s) {
    if (!s || !*s) return -1;
    int value = 0;
    for (const char *p = s; *p; ++p) {
        if (!isdigit((unsigned char)*p)) return -1;
        value = value * 10 + (*p - '0');
        if (value > 65535) return -1;
    }
    return value > 0 ? value : -1;
}

static int parse_entries(char *buffer, Entry *entries, int max_entries) {
    int count = 0;
    int in_entry = 0;
    Entry *current = NULL;

    char *save = NULL;
    char *line = strtok_r(buffer, "\n", &save);
    if (!line) return 0;
    trim_cr(line);
    if (strcmp(line, "WMGIT1") != 0) return 0;

    while ((line = strtok_r(NULL, "\n", &save)) != NULL) {
        trim_cr(line);
        if (strcmp(line, "entry") == 0) {
            if (count >= max_entries) {
                return -1;
            }
            current = &entries[count++];
            memset(current, 0, sizeof(*current));
            in_entry = 1;
            continue;
        }
        if (strcmp(line, "end") == 0) {
            in_entry = 0;
            current = NULL;
            continue;
        }
        if (!in_entry || !current) continue;

        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = '\0';
        char *key = line;
        char *value = eq + 1;
        if (strcmp(key, "scheme") == 0) current->scheme = value;
        else if (strcmp(key, "host") == 0) current->host = value;
        else if (strcmp(key, "port") == 0) current->port = value;
        else if (strcmp(key, "username") == 0) current->username = value;
        else if (strcmp(key, "password") == 0) current->password = value;
    }

    int valid = 0;
    for (int i = 0; i < count; ++i) {
        Entry *e = &entries[i];
        if (!e->scheme || !e->host || !e->port || !e->username || !e->password) {
            continue;
        }
        if (!*e->username || !*e->password) continue;
        lowercase(e->scheme);
        lowercase(e->host);
        entries[valid++] = *e;
    }
    return valid;
}

static int parse_prompt_url(
    const char *prompt,
    char *scheme_out,
    size_t scheme_size,
    char *host_out,
    size_t host_size,
    int *port_out
) {
    const char *url = NULL;
    const char *scheme = NULL;
    size_t scheme_len = 0;

    const char *https = strcasestr(prompt, "https://");
    const char *http = strcasestr(prompt, "http://");
    if (https && (!http || https < http)) {
        url = https;
        scheme = "https";
        scheme_len = 5;
    } else if (http) {
        url = http;
        scheme = "http";
        scheme_len = 4;
    } else {
        return 0;
    }

    snprintf(scheme_out, scheme_size, "%s", scheme);
    int default_port = (scheme_len == 5) ? 443 : 80;

    const char *authority = url + scheme_len + 3;
    const char *end = authority;
    while (*end && *end != '/' && *end != '?' && *end != '#' &&
           *end != '\'' && *end != '"' && *end != ')' &&
           !isspace((unsigned char)*end)) {
        ++end;
    }
    size_t authority_len = (size_t)(end - authority);
    if (authority_len == 0 || authority_len >= 512) return 0;

    char authority_buf[512];
    memcpy(authority_buf, authority, authority_len);
    authority_buf[authority_len] = '\0';

    char *hostport = authority_buf;
    char *at = strrchr(authority_buf, '@');
    if (at) {
        hostport = at + 1;
    }

    char host_buf[256];
    int port = default_port;
    if (hostport[0] == '[') {
        char *close = strchr(hostport, ']');
        if (!close) return 0;
        size_t host_len = (size_t)(close - hostport - 1);
        if (host_len == 0 || host_len >= sizeof(host_buf)) return 0;
        memcpy(host_buf, hostport + 1, host_len);
        host_buf[host_len] = '\0';
        if (close[1] == ':') {
            int parsed = parse_port(close + 2);
            if (parsed < 0) return 0;
            port = parsed;
        }
    } else {
        char *colon = strrchr(hostport, ':');
        char *first_colon = strchr(hostport, ':');
        if (colon && colon == first_colon) {
            *colon = '\0';
            int parsed = parse_port(colon + 1);
            if (parsed < 0) return 0;
            port = parsed;
        } else if (colon && first_colon != colon) {
            // Unbracketed IPv6 literal: keep it as host.
        }
        size_t host_len = strlen(hostport);
        if (host_len == 0 || host_len >= sizeof(host_buf)) return 0;
        memcpy(host_buf, hostport, host_len + 1);
    }

    lowercase(host_buf);
    size_t host_len = strlen(host_buf);
    while (host_len > 0 && host_buf[host_len - 1] == '.') {
        host_buf[--host_len] = '\0';
    }
    if (host_len == 0) return 0;
    if (strlen(host_buf) >= host_size) return 0;

    strcpy(host_out, host_buf);
    *port_out = port;
    return 1;
}

int main(int argc, char **argv) {
    if (argc < 2) return 1;
    const char *prompt = argv[1];
    int want_username = strcasestr(prompt, "username") != NULL;
    int want_password = strcasestr(prompt, "password") != NULL;
    if (!want_username && !want_password) return 1;

    const char *path = getenv("WMOBILE_GIT_ASKPASS_FILE");
    if (!path || !*path) return 1;

    FILE *fp = fopen(path, "rb");
    if (!fp) return 1;
    char *buffer = (char *)malloc(MAX_BUFFER + 1);
    if (!buffer) {
        fclose(fp);
        return 1;
    }
    size_t n = fread(buffer, 1, MAX_BUFFER, fp);
    fclose(fp);
    buffer[n] = '\0';
    if (n == 0 || n >= MAX_BUFFER) {
        free(buffer);
        return 1;
    }

    Entry entries[MAX_ENTRIES];
    int count = parse_entries(buffer, entries, MAX_ENTRIES);
    if (count <= 0) {
        free(buffer);
        return 1;
    }

    char scheme[16];
    char host[256];
    int port = 0;
    if (!parse_prompt_url(prompt, scheme, sizeof(scheme), host, sizeof(host), &port)) {
        free(buffer);
        return 1;
    }

    for (int i = 0; i < count; ++i) {
        Entry *e = &entries[i];
        int entry_port = parse_port(e->port);
        if (entry_port != port) continue;
        if (strcmp(e->scheme, scheme) != 0) continue;
        if (strcmp(e->host, host) != 0) continue;
        const char *answer = want_username ? e->username : e->password;
        fputs(answer, stdout);
        fputc('\n', stdout);
        fflush(stdout);
        free(buffer);
        return 0;
    }

    free(buffer);
    return 1;
}
