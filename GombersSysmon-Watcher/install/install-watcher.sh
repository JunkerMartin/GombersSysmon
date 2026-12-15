#!/usr/bin/env bash
# Installiert oder aktualisiert den SysmonWatcher auf dem Raspberry Pi.
#
# Vorher im Hauptverzeichnis des Projekts bauen:   mvn clean install
# (oder sysmon-watcher.jar vom Build-Rechner nach ../target/ kopieren)
# Dann:  sudo ./install-watcher.sh
#
# Abweichender Java-Pfad:  sudo JAVA_BIN=/opt/jdk-25/bin/java ./install-watcher.sh
#
# Restart: sudo systemctl restart sysmon-watcher
# Test: 
#   Zeige Ergebnisse: R="sudo -u sysmon /opt/temurin-25/bin/java -jar /opt/sysmon/sysmon-watcher.jar /etc/sysmon/watcher.properties" $R --once
#   Teste Notifocation: R="sudo -u sysmon /opt/temurin-25/bin/java -jar /opt/sysmon/sysmon-watcher.jar /etc/sysmon/watcher.properties" $R --test
# Status:
#       systemctl status sysmon-watcher --no-pager 
#       journalctl -u sysmon-watcher -n 5 --no-pager
#

set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=""
for c in "$HERE/sysmon-watcher.jar" "$HERE/../target/sysmon-watcher.jar"; do
  [[ -f "$c" ]] && { JAR="$(readlink -f "$c")"; break; }
done
MIN_JAVA=25

die() { echo "FEHLER: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "bitte mit sudo ausführen"
[[ -n "$JAR" ]] || die "sysmon-watcher.jar weder in $HERE noch in $HERE/../target gefunden"

# ---------------------------------------------------------------- Java finden und prüfen
JAVA="${JAVA_BIN:-$(command -v java || true)}"
[[ -n "$JAVA" && -x "$JAVA" ]] || die "kein java gefunden – Pfad mit JAVA_BIN=/pfad/zu/java angeben"
JAVA="$(readlink -f "$JAVA")"
JAVA_VER="$("$JAVA" -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/ {print $2}')"
[[ "${JAVA_VER%%.*}" -ge $MIN_JAVA ]] 2>/dev/null || die "$JAVA ist Java $JAVA_VER, benötigt wird Java $MIN_JAVA+"
echo ">> Java $JAVA_VER: $JAVA"

# ---------------------------------------------------------------- Benutzer & Programm
id sysmon &>/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin sysmon

UPDATE=false
systemctl is-active --quiet sysmon-watcher && UPDATE=true
install -d /opt/sysmon
[[ "$JAR" == /opt/sysmon/sysmon-watcher.jar ]] || install -m 644 "$JAR" /opt/sysmon/sysmon-watcher.jar
chmod 644 /opt/sysmon/sysmon-watcher.jar

# ---------------------------------------------------------------- Konfiguration (nie überschreiben)
install -d -m 750 -o root -g sysmon /etc/sysmon
NEW_CONFIG=false
if [[ ! -f /etc/sysmon/watcher.properties ]]; then
  install -m 640 -o root -g sysmon "$HERE/watcher.properties" /etc/sysmon/watcher.properties
  NEW_CONFIG=true
else
  echo ">> /etc/sysmon/watcher.properties existiert bereits – bleibt unverändert"
fi

# ---------------------------------------------------------------- systemd
sed "s|@JAVA@|${JAVA}|" "$HERE/sysmon-watcher.service" > /etc/systemd/system/sysmon-watcher.service
chmod 644 /etc/systemd/system/sysmon-watcher.service
systemctl daemon-reload

RUN="sudo -u sysmon $JAVA -jar /opt/sysmon/sysmon-watcher.jar /etc/sysmon/watcher.properties"
if $NEW_CONFIG; then
  # Erstinstallation: erst Konfiguration ausfüllen, dann starten
  echo
  echo "Installiert. Nächste Schritte:"
  echo "  1) sudo nano /etc/sysmon/watcher.properties   (URL, Token, Pushover, SMTP)"
  echo "  2) $RUN --once"
  echo "  3) $RUN --test"
  echo "  4) sudo systemctl enable --now sysmon-watcher"
else
  systemctl enable sysmon-watcher >/dev/null
  if $UPDATE; then systemctl restart sysmon-watcher; echo ">> Wächter aktualisiert und neu gestartet"
  else systemctl start sysmon-watcher; echo ">> Wächter gestartet"; fi
  sleep 2
  systemctl is-active --quiet sysmon-watcher || { journalctl -u sysmon-watcher -n 20 --no-pager; die "Wächter läuft nicht"; }
fi
echo "  Log: journalctl -u sysmon-watcher -f"