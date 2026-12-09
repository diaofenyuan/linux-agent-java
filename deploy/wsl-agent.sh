#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
export PATH="$HOME/.local/bin:/usr/local/bin:/usr/bin:/bin"
jar="$PWD/target/linux-aiops-agent-1.0.0.jar"
pid_file=.runtime/wsl-agent.pid
log_file=.runtime/wsl-console.log
url=http://127.0.0.1:18080

fail() {
    echo "[x] $*" >&2
    exit 1
}

require() {
    command -v "$1" >/dev/null || fail "Install $2 in WSL Ubuntu first."
}

running_pid() {
    local pid
    local -a args
    [[ -r "$pid_file" ]] && read -r pid < "$pid_file" || return 1
    [[ "$pid" =~ ^[1-9][0-9]*$ && -r "/proc/$pid/cmdline" ]] || return 1
    # 核对 Java 命令和完整 JAR 路径，避免旧 PID 指向其他程序。
    mapfile -d '' -n 4 -t args < "/proc/$pid/cmdline" || return 1
    [[ ${args[0]:-} == java && ${args[2]:-} == -jar && ${args[3]:-} == "$jar" ]] || return 1
    printf '%s\n' "$pid"
}

wait_for_health() {
    local pid=$1
    for ((attempt = 0; attempt < 60; attempt++)); do
        kill -0 "$pid" 2>/dev/null || return 1
        if curl --noproxy '*' -fs --max-time 1 "$url/api/health" | grep -q '"status":"ok"'; then
            [[ "$(running_pid)" == "$pid" ]] && return 0
        fi
        sleep 0.5
    done
    return 1
}

build_frontend() (
    require node "Node.js 22"
    require npm "npm"
    local build_dir
    build_dir=$(mktemp -d)
    trap 'rm -rf -- "$build_dir"' EXIT

    # 在 Linux 临时目录安装依赖，隔离 Windows 的 node_modules。
    tar -C frontend --exclude=./node_modules --exclude=./build --exclude=./dist -cf - . |
        tar -C "$build_dir" -xf -
    echo "[i] Building frontend in WSL ..."
    (cd "$build_dir" && npm ci --no-audit --no-fund && npm run build)
    mkdir -p frontend/build
    # 先发布资源，再更新入口，确保入口引用的文件已就绪。
    cp -a "$build_dir/build/assets" frontend/build/
    cp "$build_dir/build/index.html" frontend/build/
)

stop_agent() {
    local pid
    if pid=$(running_pid); then
        kill -TERM "$pid"
        for ((attempt = 0; attempt < 50; attempt++)); do
            running_pid >/dev/null || break
            sleep 0.2
        done
        running_pid >/dev/null && fail "WSL backend is still stopping (PID $pid)."
        echo "[ok] WSL backend stopped."
    else
        echo "[i] WSL backend is not running."
    fi
    rm -f -- "$pid_file"
}

start_agent() {
    local pid
    require curl "curl"
    if pid=$(running_pid); then
        wait_for_health "$pid" || fail "Check $log_file for startup errors."
        echo "[ok] WSL backend is already running at $url/"
        return
    fi

    [[ -z "$(ss -H -ltn 'sport = :18080')" ]] || fail "Port 18080 is already in use in WSL."
    require java "JDK 17+"
    local index=frontend/build/index.html
    if [[ ! -s "$index" || -n "$(find frontend/src frontend/index.html frontend/package*.json frontend/vite.config.ts frontend/tsconfig*.json -newer "$index" -print -quit)" ]]; then
        build_frontend
    fi
    if [[ ! -s "$jar" || -n "$(find pom.xml src/main -newer "$jar" -print -quit)" ]]; then
        require mvn "Maven 3.8+"
        echo "[i] Building backend in WSL ..."
        mvn -B -q -DskipTests package
    fi

    # 使用 IPv4 回环监听，供 WSL NAT 转发到 Windows localhost。
    # 关闭 Java 进程的锁描述符，让后续 stop.bat 能正常获取启动锁。
    nohup java -Djava.net.preferIPv4Stack=true -jar "$jar" --server.address=127.0.0.1 --server.port=18080 \
        </dev/null >"$log_file" 2>&1 9>&- &
    pid=$!
    printf '%s\n' "$pid" > "$pid_file"
    echo "[i] Waiting for WSL backend ..."
    wait_for_health "$pid" || fail "Check $log_file for startup errors."
    echo "[ok] WSL backend ready at $url/ (PID $pid). Log: $log_file"
}

mkdir -p .runtime
exec 9>.runtime/wsl-agent.lock
flock 9

case "${1:-}" in
    start) start_agent ;;
    stop) stop_agent ;;
    *) fail "Usage: bash deploy/wsl-agent.sh {start|stop}" ;;
esac
