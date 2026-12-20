#!/usr/bin/env bash
# Installiert oder aktualisiert den SysmonAgent auf Ubuntu.
#
# Vorher im Hauptverzeichnis des Projekts bauen:   mvn clean install
# Dann:  sudo ./install-agent.sh <IP-des-Raspberry-Pi>
#
# Abweichender Java-Pfad:  sudo JAVA_BIN=/opt/jdk-25/bin/java ./install-agent.sh <IP>
#
#  Kommandos:
#  Werte anzeigen:  sudo -u sysmon java -jar /opt/sysmon/sysmon-agent.jar /etc/sysmon/agent.properties --once
#  Testnachricht:   sudo -u sysmon java -jar /opt/sysmon/sysmon-agent.jar /etc/sysmon/agent.properties --test
#  Neustart:        sudo systemctl restart sysmon-agent
#  Status:          systemctl status sysmon-agent --no-pager
#                   journalctl -u sysmon-agent -n 20 --no-pager   # sollte "/alive erreichbar auf 0.0.0.0:9123" zeigen
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
JAR=""
for c in "$HERE/sysmon-agent.jar" "$HERE/../target/sysmon-agent.jar"; do
  [[ -f "$c" ]] && { JAR="$(readlink -f "$c")"; break; }
done
PI_IP="${1:-}"
MIN_JAVA=25

die() { echo "FEHLER: $*" >&2; exit 1; }

[[ $EUID -eq 0 ]] || die "bitte mit sudo ausführen"
[[ -n "$JAR" ]] || die "sysmon-agent.jar weder in $HERE noch in $HERE/../target gefunden"

# ---------------------------------------------------------------- Java finden und prüfen
JAVA="${JAVA_BIN:-$(command -v java || true)}"
[[ -n "$JAVA" && -x "$JAVA" ]] || die "kein java gefunden – Pfad mit JAVA_BIN=/pfad/zu/java angeben"
JAVA="$(readlink -f "$JAVA")"
JAVA_VER="$("$JAVA" -XshowSettings:properties -version 2>&1 | awk -F'= ' '/java.specification.version/ {print $2}')"
[[ "${JAVA_VER%%.*}" -ge $MIN_JAVA ]] 2>/dev/null || die "$JAVA ist Java $JAVA_VER, benötigt wird Java $MIN_JAVA+"
echo ">> Java $JAVA_VER: $JAVA"

# ---------------------------------------------------------------- Pakete & Benutzer
if ! command -v sensors &>/dev/null; then
  apt-get update -qq
  apt-get install -y lm-sensors
  # Sensor-Treiber erkennen (z. B. coretemp, k10temp, nct6775) – alle Fragen mit Standard beantworten
  yes "" | sensors-detect >/dev/null 2>&1 || true
fi
id sysmon &>/dev/null || useradd --system --no-create-home --shell /usr/sbin/nologin sysmon

# ---------------------------------------------------------------- Programm
UPDATE=false
systemctl is-active --quiet sysmon-agent && UPDATE=true
install -d /opt/sysmon
[[ "$JAR" == /opt/sysmon/sysmon-agent.jar ]] || install -m 644 "$JAR" /opt/sysmon/sysmon-agent.jar
chmod 644 /opt/sysmon/sysmon-agent.jar

# ---------------------------------------------------------------- Konfiguration (nie überschreiben)
install -d -m 750 -o root -g sysmon /etc/sysmon
if [[ ! -f /etc/sysmon/agent.properties ]]; then
  install -m 640 -o root -g sysmon "$HERE/agent.properties" /etc/sysmon/agent.properties
  TOKEN="$(awk -F= '/^token=/ {print $2}' /etc/sysmon/agent.properties | tr -d '[:space:]')"
  if [[ -z "$TOKEN" || "$TOKEN" == HIER_ZUFALLSWERT_EINTRAGEN ]]; then
    TOKEN="$(openssl rand -hex 24)"
    sed -i "s/^token=.*/token=${TOKEN}/" /etc/sysmon/agent.properties
  fi
  if [[ -n "$PI_IP" ]]; then  # Kommandozeile hat Vorrang vor der Vorlage
    sed -i "s/^allowed.clients=.*/allowed.clients=${PI_IP}/" /etc/sysmon/agent.properties
  else
    echo ">> Achtung: keine Pi-IP angegeben – bitte allowed.clients in /etc/sysmon/agent.properties setzen"
  fi
  echo
  echo ">> Token für den Raspberry Pi (target.<name>.token): ${TOKEN}"
  echo
else
  echo ">> /etc/sysmon/agent.properties existiert bereits – bleibt unverändert"
fi

# ---------------------------------------------------------------- systemd
sed "s|@JAVA@|${JAVA}|" "$HERE/sysmon-agent.service" > /etc/systemd/system/sysmon-agent.service
chmod 644 /etc/systemd/system/sysmon-agent.service
systemctl daemon-reload
systemctl enable sysmon-agent >/dev/null
if $UPDATE; then systemctl restart sysmon-agent; echo ">> Agent aktualisiert und neu gestartet"
else systemctl start sysmon-agent; echo ">> Agent gestartet"; fi

# ---------------------------------------------------------------- Firewall
if [[ -n "$PI_IP" ]] && command -v ufw &>/dev/null && ufw status | grep -q "Status: active"; then
  ufw allow from "$PI_IP" to any port 9123 proto tcp >/dev/null
  echo ">> ufw: Port 9123 für $PI_IP freigegeben"
fi

sleep 2
systemctl is-active --quiet sysmon-agent || { journalctl -u sysmon-agent -n 20 --no-pager; die "Agent läuft nicht"; }
R="sudo -u sysmon $JAVA -jar /opt/sysmon/sysmon-agent.jar /etc/sysmon/agent.properties"
echo
echo "Fertig. Nächste Schritte:"
echo "  1) sudo nano /etc/sysmon/agent.properties   (Pushover, SMTP, Grenzwerte, stillalive.*)"
echo "  2) $R --once     # alle Werte und Fehler, sendet nichts"
echo "  3) $R --test     # Testnachricht über Pushover und Mail"
echo "  4) sudo systemctl restart sysmon-agent"