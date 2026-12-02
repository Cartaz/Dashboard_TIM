#!/usr/bin/env bash
# Installer idempotente per Dashboard TIM.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${SCRIPT_DIR}"

export PATH="${HOME}/.cargo/bin:${PATH}"

if ! command -v cargo >/dev/null 2>&1; then
    echo "ERRORE: cargo/rustc non trovato. Installa Rust con rustup." >&2
    exit 1
fi

echo "=== Installazione Dashboard TIM (Rust) ==="
echo "[1/3] Compilazione release ottimizzata..."
cargo build --release --locked

INSTALL_DIR="${INSTALL_DIR:-${HOME}/Programmi/dashboard_tim}"
BIN_DIR="${HOME}/.local/bin"
APP_DIR="${HOME}/.local/share/applications"
ICON_DIR="${HOME}/.local/share/icons/hicolor/scalable/apps"

echo "[2/3] Installazione binario in ${INSTALL_DIR}..."
mkdir -p "${INSTALL_DIR}" "${BIN_DIR}" "${APP_DIR}" "${ICON_DIR}"
install -m 755 "${SCRIPT_DIR}/target/release/dashboard-tim" "${INSTALL_DIR}/dashboard-tim"
install -m 644 "${SCRIPT_DIR}/assets/icons/dashboard-tim.svg" "${ICON_DIR}/dashboard-tim.svg"

cat > "${BIN_DIR}/dashboard-tim" <<EOF
#!/usr/bin/env bash
# glibc legge questo limite solo all'avvio del processo.
export MALLOC_ARENA_MAX="\${MALLOC_ARENA_MAX:-2}"
exec "${INSTALL_DIR}/dashboard-tim" "\$@"
EOF
chmod 755 "${BIN_DIR}/dashboard-tim"

cat > "${APP_DIR}/dashboard-tim.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Dashboard TIM
Comment=Monitoraggio consumi dati reali linea mobile TIM (soglia 600 GB)
Exec=${BIN_DIR}/dashboard-tim
Icon=dashboard-tim
Terminal=false
Categories=Network;Utility;
StartupWMClass=dashboard-tim
EOF

echo "[3/3] Verifica binario..."
[[ -x "${INSTALL_DIR}/dashboard-tim" ]]

echo "Installazione completata."
echo "Avvio: ${BIN_DIR}/dashboard-tim"
