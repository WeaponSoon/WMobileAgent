#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

/*
 * Supervises one native tool process:
 * - runs in its own session and process group (setsid),
 * - receives SIGTERM when the Android app process dies (PR_SET_PDEATHSIG),
 * - kills its entire process group when it is asked to terminate,
 * - waits for the child and propagates its exit code.
 */
static void handle_term(int sig) {
    pid_t pgid = getpgrp();
    if (pgid > 0) {
        kill(-pgid, SIGKILL);
    }
    _exit(128 + sig);
}


static void write_pid_file(void) {
    const char *path = getenv("NATIVE_LAUNCHER_PID_FILE");
    if (!path || !*path) {
        return;
    }
    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd < 0) {
        return;
    }
    char buf[32];
    int len = snprintf(buf, sizeof(buf), "%d", (int)getpid());
    if (len > 0) {
        ssize_t ignored = write(fd, buf, (size_t)len);
        (void)ignored;
    }
    close(fd);
}

static void install_handler(int sig) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = handle_term;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(sig, &sa, NULL);
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: native_launcher <program> [args...]\n");
        return 127;
    }

    if (setsid() < 0) {
        if (setpgid(0, 0) < 0) {
            fprintf(stderr, "native_launcher: setpgid failed: %s\n", strerror(errno));
            return 127;
        }
    }

    write_pid_file();

    install_handler(SIGTERM);
    install_handler(SIGINT);
    install_handler(SIGHUP);
    install_handler(SIGQUIT);

    pid_t original_parent = getppid();
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0) {
        fprintf(stderr, "native_launcher: prctl failed: %s\n", strerror(errno));
        return 127;
    }
    if (original_parent <= 1 || getppid() != original_parent) {
        handle_term(SIGTERM);
    }

    pid_t child = fork();
    if (child < 0) {
        fprintf(stderr, "native_launcher: fork failed: %s\n", strerror(errno));
        return 127;
    }
    if (child == 0) {
        execv(argv[1], &argv[1]);
        fprintf(stderr, "native_launcher: exec %s failed: %s\n", argv[1], strerror(errno));
        _exit(127);
    }

    int status = 0;
    while (waitpid(child, &status, 0) < 0) {
        if (errno == EINTR) continue;
        fprintf(stderr, "native_launcher: waitpid failed: %s\n", strerror(errno));
        return 127;
    }
    if (WIFEXITED(status)) {
        return WEXITSTATUS(status);
    }
    if (WIFSIGNALED(status)) {
        return 128 + WTERMSIG(status);
    }
    return 1;
}
