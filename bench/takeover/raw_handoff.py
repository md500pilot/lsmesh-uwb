"""Connected FiRa takeover. Surviving handsets independently detect stale controller ranges."""
from concurrent.futures import ThreadPoolExecutor
import json
import re
import secrets
import subprocess
import sys
import time

import raw_multi as bench

PHONES = {name: (serial, model, service, address) for address, (name, serial, model, service) in bench.PEERS.items()}
PHONES['S26'] = (bench.S26, 'SM-S948U1', 'uwb', 1028)
SCRIPT = r'''set -u
cd "$1" || exit 1
exec >evidence 2>&1
. ./config
old_wifi=0
old_bt=0
changed=0
cleanup() {
    if [ "$detached_trial" = 1 ]; then
        cmd "$service" stop-ranging-session "$initial"
        cmd "$service" stop-ranging-session "$next"
    fi
    if [ "$changed" = 1 ]; then
        [ "$old_wifi" = 1 ] && svc wifi enable
        [ "$old_bt" = 1 ] && svc bluetooth enable
    fi
    rm -f config
    echo cleanup-complete
}
trap cleanup EXIT
usb_off() {
    dumpsys usb 2>/dev/null | awk '
        /^[[:space:]]*connected=/{c=$1}
        /^[[:space:]]*configured=/{f=$1}
        END{exit !(c=="connected=false" && f=="configured=false")}'
    [ "$?" = 0 ] && [ "$(dumpsys battery | awk '/USB powered:/{print $3}')" = false ]
}
wait_for_usb() {
    echo "guard-armed $(stamp)"
    deadline=$(( $(stamp) + 90000 ))
    until usb_off; do
        [ "$(stamp)" -lt "$deadline" ] || exit 8
        sleep .5
    done
    echo "usb-detached $(stamp)"
    old_wifi=$(settings get global wifi_on)
    old_bt=$(settings get global bluetooth_on)
    changed=1
    svc wifi disable
    svc bluetooth disable
    sleep 1
    [ "$(settings get global wifi_on)" = 0 ] && [ "$(settings get global bluetooth_on)" = 0 ] || exit 9
    cmd wifi status | sed -n '1p'
    dumpsys bluetooth_manager 2>/dev/null | awk 'tolower($1)=="state:" {print $1,$2; exit}'
}
stamp() { awk '{print int($1*1000)}' /proc/uptime; }
reports() { cmd "$service" get-ranging-session-reports "$1"; }
valid() { sed -n 's/.*elapsed real time nanos: \([0-9]*\), status: 0.*/\1/p' | tail -1; }
last=
if [ "$offline_election" = 1 ]; then
    if [ "$role" = dropout ]; then
        while [ ! -f trigger ]; do
            [ "$(stamp)" -lt "$trigger_deadline" ] || exit 13
            sleep .15
        done
        sleep 6
        echo "dropout-before $(stamp)"
        cmd "$service" stop-ranging-session "$initial"
        echo "dropout-after $(stamp)"
        exit 0
    fi
fi
if [ "$detached_trial" = 1 ]; then
    if [ "$role" != dropout ] && [ "$cold_usb" = 0 ]; then
        preflight=$(( $(stamp) + 16000 ))
        until [ -n "$last" ]; do
            [ "$(stamp)" -lt "$preflight" ] || exit 11
            last=$(reports "$initial" | valid)
            [ -n "$last" ] || sleep .2
        done
        echo "baseline-before-usb $(stamp)"
    fi
    wait_for_usb
    if [ "$cold_usb" = 1 ]; then
        if [ "$role" = dropout ]; then sleep 6; else sleep 1; fi
        usb_off || exit 10
        echo "cold-start-usb-detached $(stamp)"
        start=$(cmd "$service" start-fira-ranging-session -i "$initial" -c 9 -a "$address" -d "$base_dest" -t "$base_kind" -r "$base_role" -m one-to-many -u ds-twr -l 120 -s 12 -p 10 -h 2400 -e "$base_aoa" -f "$base_fields" -o provisioned -n "$key" 2>&1)
        printf '%s\n' "$start" | grep -Ei 'started|aborting' | grep -vi params
        printf '%s' "$start" | grep -qi 'ranging session started' || exit 12
    fi
    if [ "$role" = dropout ]; then
        sleep 15
        if [ "$cold_usb" = 1 ]; then
            echo "cold-baseline-unique-at-drop $(reports "$initial" | sed -n 's/.*elapsed real time nanos: \([0-9]*\), status: 0.*/\1/p' | sort -u | wc -l)"
        fi
        usb_off || exit 10
        echo "dropout-usb-detached $(stamp)"
        cmd "$service" stop-ranging-session "$initial"
        exit 0
    fi
fi
last_fresh=$(stamp)
stale_after=3000
# Preserve the connected baseline and allow the scheduled dropout to occur
# if the controller's reports stop immediately on USB disconnect.
[ "$detached_trial" = 0 ] || stale_after=23000
deadline=$(( $(stamp) + 35000 ))
while [ "$(stamp)" -lt "$deadline" ]; do
    seen=$(reports "$initial" | valid)
    now=$(stamp)
    if [ -n "$seen" ] && [ "$seen" != "$last" ]; then
        [ -n "$last" ] || echo "baseline $now"
        last="$seen"
        last_fresh="$now"
        stale_after=3000
    elif [ -n "$last" ] && [ "$((now-last_fresh))" -ge "$stale_after" ]; then
        if [ "$detached_trial" = 1 ]; then
            usb_off || exit 10
            echo "takeover-usb-detached $now"
        fi
        echo "loss $now"
        if [ "$offline_election" = 1 ]; then
            winner=$(printf '%s\n' $candidates | awk -F: '$2 >= 40 && $3 > 0' | sort -t: -k3,3nr -k4,4nr -k1,1n | head -1 | cut -d: -f1)
            [ -n "$winner" ] || exit 14
            echo "elected $winner $(stamp)"
            if [ "$winner" = "$address" ]; then
                kind=controller
                role=initiator
                dest=
                for peer in $survivor_addresses; do
                    if [ "$peer" != "$address" ]; then
                        dest="${dest:+$dest,}$peer"
                    fi
                done
            else
                kind=controlee
                role=responder
                dest=$winner
            fi
        fi
        cmd "$service" stop-ranging-session "$initial"
        echo "arm $role $(stamp)"
        reply=$(cmd "$service" start-fira-ranging-session -i "$next" -c 9 -a "$address" -d "$dest" -t "$kind" -r "$role" -m "$mode" -u ds-twr -l 120 -s "$slots" -p 10 -h 2400 -e "$aoa" -f "$fields" -o provisioned -n "$key" 2>&1)
        printf '%s\n' "$reply" | grep -Ei 'started|aborting' | grep -vi params
        printf '%s' "$reply" | grep -qi 'ranging session started' || exit 4
        for poll in 1 2 3 4; do
            sleep 2
            if [ "$detached_trial" = 1 ]; then
                usb_off || exit 10
                echo "capture-usb-detached $(stamp)"
            fi
            reports "$next" | grep 'RangingMeasurement' | sed 's/, ranging report measurement:.*//'
        done
        exit 0
    fi
    sleep .12
done
echo detection-timeout
'''


def main():
    if '--without-s26' in sys.argv:
        PHONES.pop('S26', None)
    cold_usb = '--cold-usb' in sys.argv
    unplugged = cold_usb or '--unplugged' in sys.argv
    offline_election = '--offline-election' in sys.argv
    equal_priority = '--equal-priority' in sys.argv
    if offline_election and unplugged:
        raise ValueError('Offline election keeps USB power attached')
    if equal_priority and (not offline_election or '--fold-keeper' in sys.argv):
        raise ValueError('The equal-priority case expects the lower-ID S22 to win')
    if unplugged:
        bench.OUT = bench.OUT / ('cold-usb-takeover' if cold_usb else 'unplugged-rf-takeover')
        bench.OUT.mkdir(exist_ok=True)
    successor = 'Fold3' if '--fold-keeper' in sys.argv else 'S22'
    unicast = '--unicast-successor' in sys.argv
    if unicast and len(PHONES) != 3:
        raise ValueError('Unicast successor requires two surviving handsets')
    initial = 410000 + secrets.randbelow(20000)
    next_sid = initial + 1
    key = secrets.token_hex(16).upper()
    job = '/data/local/tmp/lsmesh-handoff-' + secrets.token_hex(5)

    def shell(name, command, data=None):
        return bench.shell(PHONES[name][0], command, data)

    def config(name, controller):
        _, _, service, address = PHONES[name]
        initiating = name == controller
        dest = ','.join(str(row[3]) for n,row in PHONES.items() if n != name and (n != 'S21' or controller == 'S21')) if initiating else str(PHONES[controller][3])
        kind = 'controller' if initiating else 'controlee'
        role = 'initiator' if initiating else 'responder'
        aoa, fields = ('none','tof') if name=='S26' or '--distance-only-baseline' in sys.argv or ('--distance-only-successor' in sys.argv and controller != 'S21') else ('enabled','tof,azimuth,elevation,aoa-fom')
        return service,address,dest,kind,role,aoa,fields

    for name, (_, model, _, _) in PHONES.items():
        if shell(name,'getprop ro.product.model') != model:
            raise RuntimeError(f'{name} identity not confirmed')
    print(job,flush=True)
    result={'successor':successor,'successor_mode':'unicast' if unicast else 'one-to-many','initial_session':initial,'takeover_session':next_sid,'devices':{}}
    survivors=tuple(name for name in PHONES if name != 'S21')
    result['offline_election'] = offline_election
    candidates = ''
    if offline_election:
        for name in ('S22', 'Fold3'):
            battery = shell(name, "dumpsys battery | awk '$1 == \"level:\" {print $2; exit}'")
            if not battery.isdecimal() or int(battery) < 40:
                raise RuntimeError(f'{name} must have at least 40 percent battery for the two-candidate test')
            priority = int(not equal_priority and name == successor)
            candidates += f'{PHONES[name][3]}:{battery}:{len(survivors)-1}:{priority} '
        result['preloaded_candidates'] = candidates.split()
        result['expected_winner_address'] = PHONES[successor][3]
    prepared=[]
    attempted=[]
    try:
        for name in (*survivors,'S21'):
            service,address,dest,kind,role,aoa,fields=config(name,'S21')
            params=(f'cmd {service} start-fira-ranging-session -i {initial} -c 9 -a {address} -d {dest} '
                    f'-t {kind} -r {role} -m one-to-many -u ds-twr -l 120 -s 12 -p 10 -h 2400 '
                    f'-e {aoa} -f {fields} -o provisioned -n {key}\n')
            attempted.append(name)
            if not cold_usb and 'ranging session started' not in shell(name,'sh',params.encode()).lower():
                raise RuntimeError(f'{name} baseline rejected')
        for name in ((*survivors,'S21') if (unplugged or offline_election) else survivors):
            service,address,dest,kind,role,aoa,fields=config(name,successor)
            if name=='S21': role='dropout'
            mode, slots = ('unicast',6) if unicast else ('one-to-many',12)
            _,_,base_dest,base_kind,base_role,base_aoa,base_fields=config(name,'S21')
            cfg=f'cold_usb={int(cold_usb)}\nbase_dest={base_dest}\nbase_kind={base_kind}\nbase_role={base_role}\nbase_aoa={base_aoa}\nbase_fields={base_fields}\nmode={mode}\nslots={slots}\ndetached_trial={int(unplugged)}\ninitial={initial}\nnext={next_sid}\nservice={service}\naddress={address}\ndest={dest}\nkind={kind}\nrole={role}\naoa={aoa}\nfields={fields}\nkey={key}\n'
            cfg += f'offline_election={int(offline_election)}\n'
            if offline_election:
                addresses = ' '.join(str(PHONES[name][3]) for name in survivors)
                uptime = float(shell(name, "cut -d' ' -f1 /proc/uptime"))
                cfg += f"candidates='{candidates}'\nsurvivor_addresses='{addresses}'\ntrigger_deadline={round((uptime+35)*1000)}\n"
            shell(name,f'umask 077; mkdir {job}; cat > {job}/guard.sh',SCRIPT.encode())
            prepared.append(name)
            shell(name,f'umask 077; cat > {job}/config',cfg.encode())
            shell(name,f'toybox nohup sh {job}/guard.sh {job} >/dev/null 2>&1 </dev/null &')
        if unplugged:
            for name in PHONES:
                for _ in range(38):
                    evidence = shell(name,f'cat {job}/evidence')
                    if 'guard-armed' in evidence and (cold_usb or name == 'S21' or 'baseline-before-usb' in evidence):
                        break
                    time.sleep(.35)
                else:
                    raise RuntimeError(f'{name} detach guard or baseline confirmation failed')
            print('UNPLUG READY',flush=True)
            deadline=time.monotonic()+130
            saw_disconnect=False
            while time.monotonic()<deadline:
                connected=[bool(shell(name,'getprop ro.product.model')) for name in PHONES]
                saw_disconnect = saw_disconnect or not any(connected)
                if saw_disconnect and all(connected):
                    break
                time.sleep(1)
            else:
                raise RuntimeError('The unplugged trial did not complete a USB disconnect and reconnect cycle')
            result['dropout_log']=shell('S21',f'cat {job}/evidence')
        else:
            with ThreadPoolExecutor() as pool:
                for _ in range(16):
                    logs=list(pool.map(lambda n:shell(n,f'cat {job}/evidence'),survivors))
                    if all('baseline ' in log for log in logs): break
                    time.sleep(.3)
                else: raise RuntimeError('A surviving phone did not establish a valid baseline')
                if not offline_election:
                    result['before_stop'] = dict(zip(survivors,pool.map(lambda n:float(shell(n,"cut -d' ' -f1 /proc/uptime")),survivors)))
                    result['stop_s21'] = shell('S21',f'cmd uwb stop-ranging-session {initial}')
                    result['after_stop'] = dict(zip(survivors,pool.map(lambda n:float(shell(n,"cut -d' ' -f1 /proc/uptime")),survivors)))
            if offline_election:
                from host_isolation import adb_listening, reserve_com_ports, samsung_modem_ports

                ports = samsung_modem_ports()
                result['reserved_modem_ports'] = ports
                with reserve_com_ports(ports):
                    shell('S21', f'touch {job}/trigger')
                    try:
                        subprocess.run([bench.ADB, 'kill-server'], check=True, capture_output=True)
                        print('ADB down. On-phone timer and eligibility rules are active.', flush=True)
                        deadline = time.monotonic() + 25
                        evidence = []
                        while time.monotonic() < deadline:
                            evidence.append(not adb_listening())
                            time.sleep(.25)
                        result['adb_absent_checks'] = sum(evidence)
                        result['adb_total_checks'] = len(evidence)
                    finally:
                        subprocess.run([bench.ADB, 'start-server'], check=True, capture_output=True)
                for _ in range(20):
                    if all(shell(name, 'getprop ro.product.model') == PHONES[name][1] for name in PHONES):
                        break
                    time.sleep(.5)
                result['dropout_log'] = shell('S21', f'cat {job}/evidence')
            else:
                time.sleep(9)
        for name in survivors:
            service=PHONES[name][2]
            log=shell(name,f'cat {job}/evidence')
            fresh='' if unplugged else shell(name,f'cmd {service} get-ranging-session-reports {next_sid}')
            stamps=sorted(set(map(int,re.findall(r'elapsed real time nanos: (\d+), status: 0',log+'\n'+fresh))))
            result['devices'][name]={
                'events':[line for line in log.splitlines() if not line.startswith('RangingReport')],
                'first_valid_ms':stamps[0]/1e6 if stamps else None,
                'unique_in_two_cache_reads':len(stamps),
            }
            (bench.OUT/f'{name}-takeover.log').write_text(log,encoding='utf8')
    finally:
        for name in attempted:
            service=PHONES[name][2]
            if name in prepared: shell(name,f"pkill -f '^sh {job}/guard.sh ' || true")
            for sid in (initial,next_sid):
                shell(name,f'cmd {service} stop-ranging-session {sid}')
            if name in prepared:
                shell(name,f'rm -f {job}/config {job}/guard.sh {job}/evidence {job}/trigger; rmdir {job}')
        (bench.OUT/'rf-takeover-summary.json').write_text(json.dumps(result,indent=2),encoding='utf8')
        print(result,flush=True)


if __name__ == '__main__':
    main()
