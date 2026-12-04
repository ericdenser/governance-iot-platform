#include "gov_sensor_script.h"
#include "gov_port_linux.h"

#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>
#include <string>
#include <vector>

#include "cJSON.h"

#define MAX_VALUES 16

struct Value { char name[16]; float value; };

static std::string     s_command;
static char            s_code[25] = "script";
static pthread_mutex_t s_lock = PTHREAD_MUTEX_INITIALIZER;
static Value           s_values[MAX_VALUES];
static int             s_count = 0;
static volatile pid_t  s_pid = -1;
static volatile bool   s_alive = false;

// The application names its sensor in a GOVSENSOR:{"code":...} line near the top of the file
static void load_declared_code(void) {
    const char* app = gov_port_linux_app_path();
    if (app[0] == '\0') return;
    FILE* f = fopen(app, "r");
    if (!f) return;
    char head[4096] = "";
    size_t n = fread(head, 1, sizeof(head) - 1, f);
    fclose(f);
    head[n] = '\0';

    char* mark = strstr(head, "GOVSENSOR:");
    if (!mark) return;
    char* json = mark + strlen("GOVSENSOR:");
    char* end = strchr(json, '\n');
    if (end) *end = '\0';

    cJSON* root = cJSON_Parse(json);
    cJSON* code = cJSON_GetObjectItem(root, "code");
    if (cJSON_IsString(code)) {
        const char* c = code->valuestring;
        size_t len = strlen(c);
        bool ok = len >= 1 && len <= 24;
        for (size_t i = 0; ok && i < len; i++) {
            ok = (c[i] >= 'a' && c[i] <= 'z') || (c[i] >= '0' && c[i] <= '9') || c[i] == '_';
        }
        if (ok) snprintf(s_code, sizeof(s_code), "%s", c);
    }
    cJSON_Delete(root);
}

void gov_sensor_script_configure(const char* command) {
    s_command = command ? command : "";
    load_declared_code();
}

static void parse_line(const char* line) {
    cJSON* root = cJSON_Parse(line);
    if (!cJSON_IsObject(root)) { cJSON_Delete(root); return; }

    Value parsed[MAX_VALUES];
    int n = 0;
    for (cJSON* item = root->child; item != nullptr && n < MAX_VALUES; item = item->next) {
        if (!cJSON_IsNumber(item) || item->string == nullptr) continue;
        snprintf(parsed[n].name, sizeof(parsed[n].name), "%s", item->string);
        parsed[n].value = (float)item->valuedouble;
        n++;
    }
    cJSON_Delete(root);
    if (n == 0) return;

    pthread_mutex_lock(&s_lock);
    memcpy(s_values, parsed, sizeof(Value) * n);
    s_count = n;
    pthread_mutex_unlock(&s_lock);
}

static void* reader(void* arg) {
    FILE* out = (FILE*)arg;
    char line[1024];
    while (fgets(line, sizeof(line), out) != nullptr) parse_line(line);
    fclose(out);

    int status = 0;
    if (s_pid > 0) waitpid(s_pid, &status, 0);
    s_pid = -1;
    s_alive = false;
    pthread_mutex_lock(&s_lock);
    s_count = 0;
    pthread_mutex_unlock(&s_lock);
    return nullptr;
}

static bool start() {
    std::string cmd = s_command;
    size_t at = cmd.find("{app}");
    if (at != std::string::npos) {
        const char* app = gov_port_linux_app_path();
        if (app[0] == '\0') return false;   // nothing installed yet
        cmd.replace(at, 5, app);
    }
    if (cmd.empty()) return false;

    int fds[2];
    if (pipe(fds) != 0) return false;
    pid_t pid = fork();
    if (pid < 0) { close(fds[0]); close(fds[1]); return false; }
    if (pid == 0) {
        // own group, so the whole command line can be stopped at once
        setpgid(0, 0);
        dup2(fds[1], STDOUT_FILENO);
        close(fds[0]);
        close(fds[1]);
        execl("/bin/sh", "sh", "-c", cmd.c_str(), (char*)nullptr);
        _exit(127);
    }
    close(fds[1]);
    s_pid = pid;
    s_alive = true;

    pthread_t t;
    pthread_create(&t, nullptr, reader, fdopen(fds[0], "r"));
    pthread_detach(t);
    return true;
}

void gov_sensor_script_stop(void) {
    pid_t pid = s_pid;
    if (pid > 0) kill(-pid, SIGTERM);
}

static bool probe(void) {
    if (!s_alive) start();
    return s_alive;
}

// Metric names must outlive the call: the core keeps the pointer
static char s_metric_names[GOV_SENSOR_MAX_READINGS][16];

static int read(gov_reading_t* out, int max) {
    pthread_mutex_lock(&s_lock);
    int n = s_count < max ? s_count : max;
    if (n > GOV_SENSOR_MAX_READINGS) n = GOV_SENSOR_MAX_READINGS;
    for (int i = 0; i < n; i++) {
        memcpy(s_metric_names[i], s_values[i].name, sizeof(s_metric_names[i]));
        out[i].metric = s_metric_names[i];
        out[i].value  = s_values[i].value;
    }
    pthread_mutex_unlock(&s_lock);
    return n;
}

int gov_sensor_script_extra(sensor_reading_t* out, int max) {
    pthread_mutex_lock(&s_lock);
    int n = 0;
    for (int i = GOV_SENSOR_MAX_READINGS; i < s_count && n < max; i++, n++) {
        memcpy(out[n].key, s_values[i].name, sizeof(out[n].key));
        out[n].value = s_values[i].value;
    }
    pthread_mutex_unlock(&s_lock);
    return n;
}

const gov_sensor_t gov_sensor_script = {
    .code             = s_code,
    .sample_period_ms = 1000,
    .probe            = probe,
    .init             = nullptr,
    .read             = read,
    .info             = GOV_SENSOR_INFO("{\"code\":\"script\",\"pins\":{},\"metrics\":[]}"),
    .hotplug          = true,
};
