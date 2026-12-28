#!/bin/sh
# Runs efira-mtkd -follow as the shell user against made-up logger files on any phone: no root, the phone's own logger is
# not touched.   ./follow.sh [adb serial]
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
serial="${1:-}"
adb() { command adb ${serial:+-s "$serial"} "$@"; }
ndk="$(ls -d "${ANDROID_HOME:-$HOME/Library/Android/sdk}"/ndk/* | sort | tail -1)"
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
out="$(mktemp -d)"
# A folder of its own: two runs on one phone would delete each other's.
d=/data/local/tmp/efira-follow-$$
# With whatever of it still runs: a recording begun by hand goes on for good.
finish() { rm -rf "$out"; adb shell "kill -9 \$(pgrep -f '[e]fira-follow-$$/') 2>/dev/null; sleep 0.5; rm -rf $d"; }
trap finish EXIT
"$bin/aarch64-linux-android29-clang" -O1 -Wall -Wextra -include "$here/stand.h" -DRUN_FOLDER="\".\"" -DBOOT_ID="\"boot\"" -DASKED_S=6 -DLOGGER_AM="\"$d/am\"" -DFILTER_FOLDER="\"menu\"" -DFILTER_AUTO_DIR="\".\"" -DFILTER_AUTO_MS=4000 -DFILTER_SECTION_MS=3000 -DFILTER_EXTRACT_MS=4000 -DNR_MODEM=1 -DLOGCAT="\"$d/logcat\"" -DPLS_HELD_EVERY_MS=5000 -o "$out/helper" "$here/../../efira-mtkd.c" -ldl
# The same for a modem without the agent.
"$bin/aarch64-linux-android29-clang" -O1 -Wall -Wextra -include "$here/stand.h" -DRUN_FOLDER="\".\"" -DBOOT_ID="\"boot\"" -DLOGGER_AM="\"$d/am\"" -DFILTER_FOLDER="\"menu\"" -DFILTER_AUTO_DIR="\".\"" -DFILTER_AUTO_MS=4000 -DORDER_AGAIN_MS=5000 -DORDER_LISTEN_MS=4000 -DLEND_ASK_MS=9000 -DNR_MODEM=0 -DQUIET_APP="\"none\"" -o "$out/helper0" "$here/../../efira-mtkd.c" -ldl
# And with the order through the daemon's memory mode.
"$bin/aarch64-linux-android29-clang" -O1 -Wall -Wextra -include "$here/stand.h" -DRUN_FOLDER="\".\"" -DBOOT_ID="\"boot\"" -DLOGGER_AM="\"$d/am\"" -DFILTER_FOLDER="\"menu\"" -DFILTER_AUTO_DIR="\".\"" -DFILTER_AUTO_MS=4000 -DORDER_AGAIN_MS=5000 -DNR_MODEM=0 -DLOGCAT="\"$d/logcat\"" -o "$out/helper1" "$here/../../efira-mtkd.c" -ldl
# The logger daemon's socket, for the case where the folder is closed to this user.
"$bin/aarch64-linux-android29-clang" -O1 -Wall -Wextra -o "$out/fake_emd" "$here/fake_emd.c"
python3 -I "$here/follow.py" make "$out"
# The logger's app and the logger: "start" writes the two files one after the other in uneven pieces, "stop" closes the one written.
# With the helper's filter chosen, the log depends on what the file asks of the modem: one with the ID ranges named, or
# with the requests for them taken. "extract" lays out the phone's own filters, as the case says; its modem's generation is
# what the log's head says. With "warns" it asks before it records to the public storage and goes on once there is "ok"; stopped
# while set to that storage, it warns again ("left"). Its choice of a filter lies beside the log.
cat > "$out/am" <<'AM'
#!/system/bin/sh
d=${0%/*}; t=$d/$CASE; p=catcher_filter_1_ulwctg_n_
all="$*"; name=${all#*cmd_name }; name=${name%% *}
case "$all" in *" -n gone/"*) echo "$all" >> $t/gone.log; exit 0 ;; esac
# The logger's daemon closes a flush's file once the log has been silent (2.3 s after the flush; "paced" is that long), copies it
# under another name and renames it, if a path was told since the file before; without one it stays in /data. It is through with it 13 ms later.
if [ "$1" = -copies ]; then
  if [ -f $t/paced ]; then sleep 2.3; else sleep 1.2; fi
  base=$(cat $t/emd/path); to=$base/MDLog1_2026_0000_0000$(printf %02d $2).muxz
  if [ ! -f $t/emd/custom ]; then echo "$2" >> $t/kept.log; exit 0; fi
  : > $t/busy
  # The head of a file made with its flush's counter gets the second of the flush ("oddhead": of another time).
  part=$to.tmp; [ -f $t/inplace ] && part=$to
  cp $3 $part
  case "${3##*/}" in ring*|sec*) s=$4; [ -f $t/oddhead ] && s=$((s - 100))
    printf "$(printf '\\%03o\\%03o\\%03o\\%03o' $((s & 255)) $((s >> 8 & 255)) $((s >> 16 & 255)) $((s >> 24 & 255)))" | dd of=$part bs=1 seek=$(cat $d/second) conv=notrunc 2>/dev/null ;; esac
  [ $part = $to ] || mv $part $to
  echo "$(date +%s.%N) file" >> $t/pace.log; sleep 0.013; rm -f $t/emd/custom $t/busy
  exit 0
fi
# A command the app forwards to the logger's daemon as it is (an unknown ADB cmd_name), when this case has an app that does.
# The logger's daemon by the rules of its own code: one chosen filter is looked for every 2 s from the start on, a flush points
# it at a folder without one, and having lost a choice it gives the modem the small set. After meta_mdfilter it answers some
# commands without doing them, until pull_mdlog_stop ("stop" is the app's word for setauto,0 and deep_pause). "quick": its looks come so often that one falls beside any choice.
if [ -f $t/daemon ]; then
  m=$t/dm; mkdir -p $m; [ "$1" = -looks ] || { echo "$name" >> $t/daemon.log; echo "$(date +%s.%N) $name" >> $m/commands; }
  tells() { echo "$(date +%s.%N) I EMDLOGGER1: $1" >> $m/logcat; }
  gives() { tells "passFilter: filter successfully sent:$1"; echo "$1" > $m/now; }
  choice() { f=$(cat "$(cat $m/config 2>/dev/null)/filter_config" 2>/dev/null); f=$t/menu/${f##*/}; [ "$f" != "$t/menu/" ] && [ -f "$f" ] && echo "$f"; }
  small=/data/mdlog/catcher_filter_PLS_PS_ONLY.bin
  if [ "$1" = -looks ]; then had=
    # From a stop it takes the daemon two seconds to begin, from a pause none.
    [ -f $m/paused ] || sleep 2; rm -f $m/paused; tells "Detect filter thread started!"
    while [ "$(cat $m/run 2>/dev/null)" = "$2" ]; do f=$(choice)
      if [ -n "$f" ]; then [ "$(cat $m/now)" = "$f" ] || gives "$f"; had=1; elif [ -n "$had" ]; then gives $small; had=; fi
      if [ -f $t/quick ]; then sleep 0.2; else sleep 2; fi; done
    exit 0
  fi
  case "$name" in set_storage_path,*|setauto,*|deep_start,*|deep_pause|stop) if [ -f $m/noted ]; then echo "$name" >> $t/refused.log; echo "Broadcast completed: result=0"; exit 0; fi ;; esac
  case "$name" in
  deep_start,3) rm -f $m/stop.*; echo $$ > $m/run; gives $small
    echo "$(cat $t/emd/path)/debuglogger/mdlog1_config" > $m/config; CASE=$CASE sh $0 -looks $$ >/dev/null 2>&1 & ;;
  deep_pause) rm -f $m/run; : > $m/paused ;;
  stop) rm -f $m/run $m/paused ;;
  meta_mdfilter,0) [ -f $t/unknown ] || { : > $m/noted; f=$(choice); gives "${f:-$small}"; } ;;
  # "loses": the first of these after a filter does not get through.
  pull_mdlog_stop) if [ -f $t/loses ] && [ -f $m/noted ]; then rm -f $t/loses; else rm -f $m/noted; fi ;;
  *"log_flush"*) echo $t/none > $m/config ;;
  esac
fi
# A Helio's daemon told through its app to keep the log in memory: it sends the modem what is chosen under the path told before.
# "unread": it may not read there.
# "lost": none of these gets through, and the recording before goes on.
if [ -f $t/quiet ]; then
  if [ -f $t/lost ]; then case "$name" in silent_log_path,*|deep_pause|deep_start,3) exit 0 ;; esac; fi
  case "$name" in
  silent_log_path,*) echo path >> $t/am.log; printf %s "${name#*,}" > $t/quiet.path; echo "Broadcast completed: result=0"; exit 0 ;;
  deep_pause) echo pause >> $t/am.log; touch $t/stop; echo "Broadcast completed: result=0"; exit 0 ;;
  deep_start,3) echo memory >> $t/am.log; mkdir -p $t/dm; f=$(cat "$(cat $t/quiet.path)/debuglogger/mdlog1_config/filter_config" 2>/dev/null); f=$t/menu/${f##*/}
    if [ -f "$f" ] && [ ! -f $t/unread ]; then sleep 0.6
      cp $f $t/order.$(($(ls $t | grep -c '^order\.') + 1)); [ ! -f $t/mute ] && cmp -s $f $d/order-on.bin && touch $t/heeded
      echo "$(date +%s.%N) I EMDLOGGER1: passFilter: filter successfully sent:$f" >> $t/dm/logcat
    fi
    echo "Broadcast completed: result=0"; exit 0 ;;
  # Between recordings it logs into memory again, and makes its folders under the path it still has.
  stop) [ -s $t/quiet.path ] && mkdir -p "$(cat $t/quiet.path)/debuglogger/mdlog1_config" ;;
  esac
fi
# A Dimensity's daemon told the same way: the modem gets the file chosen under the path, and with "frames" in it its answer lies in
# the memory, which a flush lays out at the path and forgets that. "late": not before the second flush; "mutes": never.
if [ -f $t/exchanges ]; then
  case "$name" in
  silent_log_path,*) echo path >> $t/am.log; printf %s "${name#*,}" > $t/quiet.path; exit 0 ;;
  deep_pause) echo pause >> $t/am.log; touch $t/stop; rm -f $t/inmemory; exit 0 ;;
  deep_start,3) echo memory >> $t/am.log; mkdir -p $t/dm; f=$(cat "$(cat $t/quiet.path)/debuglogger/mdlog1_config/filter_config" 2>/dev/null)
    if [ -n "$f" ] && [ -f "$f" ]; then sleep 0.6; cp "$f" $t/given.$(($(ls $t | grep -c '^given\.') + 1)); : > $t/inmemory
      echo "$(date +%s.%N) I EMDLOGGER1: passFilter: filter successfully sent:$f" >> $t/dm/logcat; fi
    exit 0 ;;
  log_flush) echo flush >> $t/am.log; n=$(($(cat $t/flushes 2>/dev/null || echo 0) + 1)); echo $n > $t/flushes; to=$(cat $t/quiet.path)
    ( sleep 1.2; src=$d/b15.muxz; [ -f $t/inmemory ] && [ ! -f $t/mutes ] && { [ ! -f $t/late ] || [ $n -gt 1 ]; } && src=$d/inject15.muxz
      if [ -n "$to" ]; then cp $src $to/MDLog1_2026_0000_0000$(printf %02d $n).muxz.tmp && mv $to/MDLog1_2026_0000_0000$(printf %02d $n).muxz.tmp $to/MDLog1_2026_0000_0000$(printf %02d $n).muxz; : > $t/quiet.path; fi ) >/dev/null 2>&1 &
    exit 0 ;;
  esac
fi
case "$name" in
silent_log_path,*)
  if [ -f $t/redirectapp ]; then
    echo "$name" >> $t/emd_app.log
    [ -f $t/pls ] && echo "$name" >> $t/pls.log
    base=${name#silent_log_path,}
    if [ "$base" != "/data" ]; then mkdir -p $t/emd; printf %s "$base" > $t/emd/path
      # "deaf": the path of the third flush does not get through.
      if [ -f $t/deaf ] && [ "$(cat $t/pls.count 2>/dev/null)" = 3 ]; then rm -f $t/deaf; else : > $t/emd/custom; fi; fi
    echo "Broadcast completed: result=0"
    exit 0
  fi
  echo "java.lang.SecurityException: not today"
  exit 1 ;;
esac
# The PLS mode of the logger: its start and each log_flush copy the made-up log into the path it was last told.
if [ -f $t/pls ]; then
  case "$name" in setauto,3|deep_start,3|deep_pause) echo "$name" >> $t/pls.log; echo "Broadcast completed: result=0"; exit 0 ;; esac
fi
# The daemon's own start, sent as it is through the app: setauto and deep_start start logging.
if [ "$name" = "setauto,2" ]; then [ -f $t/pls ] && echo "$name" >> $t/pls.log; echo "Broadcast completed: result=0"; exit 0; fi
case "$name" in set_storage_path,*) echo "Broadcast completed: result=0"; exit 0 ;; esac
if [ "$name" = "deep_start,2" ]; then set -- "${all/cmd_name deep_start,2/cmd_name start}"; fi
# Where it writes, and whether to files at all, as it was last told.
log=$t/log; case "$(cat $t/storage 2>/dev/null)" in ""|system_data) ;; card) log=$t/cards/1234-ABCD/log ;; *) log=$t/shared ;; esac
# Told by the daemon to write elsewhere (silent_log_path): the base of its folder.
[ -s $t/emd/path ] && log=$(cat $t/emd/path)/debuglogger/mdlog1
of=$(cat $t/generation 2>/dev/null)
# Samsung's daemon: "older" or "newer" of its two layouts, and its ending of a file being written.
live=.muxz.tmp; conf=${log}_config
case "$(cat $t/samsung 2>/dev/null)" in older) log=$t/log/cp/mdlog1; conf=${log}_config; live=.muxz.muxz ;; newer) log=$t/log/cp; conf=$log/mdlog1_config; live=.muxz.muxz ;; esac
[ -f $t/lazy ] && sleep 1.5
case "$*" in
*"cmd_name log_flush"*)
  now=$(date +%s.%N); [ -f $t/pls ] && echo log_flush >> $t/pls.log && echo "$now flush" >> $t/pace.log
  [ -f $t/busy ] && echo early >> $t/early.log
  base=$(cat $t/emd/path 2>/dev/null)
  if [ -f $t/pls ] && [ -n "$base" ] && [ -f $d/pls.muxz ]; then
    src=$d/pls.muxz
    if [ -f $t/daemon ] && case "$(cat $t/dm/now)" in *Efira.bin) true ;; *) false ;; esac; then
      size=$(stat -c %s "$t/menu/${p}Efira.bin" 2>/dev/null)
      while read what bytes; do [ "$bytes" = "$size" ] && [ -f $d/$what.muxz ] && src=$d/$what.muxz; done < $d/sizes
    fi
    n=$(cat $t/pls.count 2>/dev/null || echo 0); n=$((n+1)); echo $n > $t/pls.count
    # The logger's memory as it stood at each flush; none after the last.
    if [ -f $t/ring ]; then src=$d/$(cat $t/ring)$n.muxz; [ -f $src ] || exit 0; fi
    CASE=$CASE sh $0 -copies $n $src ${now%.*} >/dev/null 2>&1 &
  fi ;;
"force-stop "*) echo quit >> $t/am.log; touch $t/quit ;;
*"cmd_name start"*) [ -n "$ANSWERED" ] || echo start >> $t/am.log
  if [ -f $t/warns ] && [ $log = $t/shared ] && [ -z "$ANSWERED" ]; then
    ( n=0; while [ ! -f $t/ok ] && [ ! -f $t/quit ] && [ $n -lt 100 ]; do sleep 0.2; n=$((n+1)); done; [ -f $t/ok ] && ANSWERED=1 exec $0 "$@" ) >/dev/null 2>&1 &
    exit 0
  fi
  [ -f $t/warns ] || [ -f $t/samsung ] && [ ! -f $t/silent ] && mkdir -p $conf && [ ! -e $conf/filter_config ] && : > $conf/filter_config
  [ -f $t/never ] && exit 0; [ -f $t/memory ] && exit 0; [ -f $t/pls ] && exit 0; rm -f $t/stop
  # "dated": its folders are named by the time, one for each start, as a logger's are.
  to=MDLog1_x; [ -f $t/dated ] && to=MDLog1_$(date +%Y_%m%d_%H%M%S); mkdir -p $log/$to; cd $log/$to
  # The dump of a modem that stopped, newer than the log.
  [ -f $t/dump ] && ( while [ ! -f $t/stop ]; do echo dump >> MDLog1_x_data.muxz; sleep 0.2; done ) >/dev/null 2>&1 &
  play="a b"; [ -f $t/held ] && play=h; config=$conf/filter_config; ours=$t/menu/${p}Efira.bin
  if [ -f $t/classic ]; then
    cp $d/meta.EDB MDDB.META_x.EDB; [ -f $t/bare ] || cp $d/db.EDB MDDB_PHONE_x.EDB
    case "$(cat $config 2>/dev/null)" in *Efira.bin) [ -f $ours ] && echo with-ours >> $t/am.log ;; esac
    # It looks every so often whether the file chosen is there and new, and sends it to a modem that keeps its orders.
    ( last=; n=$(ls $t | grep -c '^order\.')
      while [ ! -f $t/stop ]; do now=
        case "$(cat $config 2>/dev/null)" in *Efira.bin) now=$(stat -c %i.%Y $ours 2>/dev/null) ;; esac
        if [ -n "$now" ] && [ "$now" != "$last" ]; then n=$((n+1)); cp $ours $t/order.$n
          # A phone at rest: reports for a moment after the first order, and none for the same one again.
          cmp -s $ours $d/order-on.bin && [ ! -f $t/mute ] && [ ! -f $t/rested ] && touch $t/heeded && [ -f $t/rests ] && ( touch $t/rested; sleep 2; rm -f $t/heeded ) &
          cmp -s $ours $d/order-on.bin && sleep 0.1; cmp -s $ours $d/order-off.bin && rm -f $t/heeded; fi
        last=$now; if [ -f $t/early ]; then sleep 2; else sleep 0.4; fi; done ) >/dev/null 2>&1 &
    ( : > c$live
      for f in $d/c.??; do [ -f $t/stop ] && break; cat $f >> c$live; [ -f $t/heeded ] || [ -f $t/early ] && cat $d/report >> c$live; if [ -f $t/slow ]; then sleep 0.7; else sleep 0.1; fi; done
      while [ -d $conf ] || [ -f $t/samsung ] && [ ! -f $t/stop ]; do [ -f $t/heeded ] && cat $d/report >> c$live; sleep 0.4; done
      mv c$live c.muxz ) >/dev/null 2>&1 &
    exit 0
  fi
  if [ -f $t/samsung ]; then
    [ -s $config ] && echo at-start >> $t/am.log
    # What is chosen during the recording goes to the modem over what is in force; its answers come between two pieces.
    ( last=; i=0; n=$(ls $t | grep -c '^sent\.'); quiet=; cat $d/top$of > s$live
      while [ ! -f $t/stop ]; do now=
        [ -n "$quiet" ] || cat $d/s.$((i % 20)) >> s$live; i=$((i+1))
        case "$(cat $config 2>/dev/null)" in *Efira.bin) now=$(stat -c %i.%Y $ours 2>/dev/null) ;; esac
        if [ -n "$now" ] && [ "$now" != "$last" ]; then n=$((n+1)); cp $ours $t/sent.$n
          [ -f $t/empties ] && quiet=1
          [ -f $t/mute ] || for what in ask full; do cmp -s $ours $d/over$of-$what.bin && cat $d/said-$what >> s$live; done; fi
        last=$now; sleep 0.25; done
      mv s$live s.muxz ) >/dev/null 2>&1 &
    exit 0
  fi
  case "$(cat $config 2>/dev/null)" in *Efira.bin)
    size=$(stat -c %s $t/menu/${p}Efira.bin); echo $size >> $t/filter.log; cp $t/menu/${p}Efira.bin $t/sent.$size
    [ -f $t/mute ] || while read what bytes; do [ "$bytes" = "$size" ] && play=$what; done < $d/sizes
    if [ -f $t/miss ] && [ "$play" != "a b" ]; then
      n=$(cat $t/miss.count 2>/dev/null || echo 0); [ "$n" -lt "$(cat $t/miss)" ] && play="a b"; echo $((n+1)) > $t/miss.count
    fi
    if [ -f $t/inject_size ] && [ "$size" = "$(cat $t/inject_size)" ]; then echo inject >> $t/inject.log; cp $t/menu/${p}Efira.bin $t/sent.inject; play=inject; fi ;;
  esac
  ( for f in $play; do i=0; : > $f.muxz.tmp
      while [ $i -lt 40 ]; do [ -f $t/cut ] && exit; [ -f $t/stop ] && break; dd if=$d/$f$of.muxz bs=100003 skip=$i count=1 2>/dev/null >> $f.muxz.tmp; i=$((i+1)); if [ -f $t/slow ]; then sleep 0.7; else sleep 0.1; fi; done
      mv $f.muxz.tmp $f.muxz; [ -f $t/stop ] && break; done ) >/dev/null 2>&1 & ;;
# "misses": the first stop does not get through.
*"cmd_name stop"*) echo stop >> $t/am.log; if [ -f $t/misses ]; then rm $t/misses; exit 0; fi; touch $t/stop
  # It answers once it has stopped.
  if [ -f $t/warns ]; then sleep 1.5; [ $log = $t/shared ] && echo left >> $t/am.log; fi ;;
*"cmd_name switch_logpath_"*) echo $name >> $t/am.log; echo ${name#switch_logpath_} > $t/storage; [ -f $t/refused ] && echo "java.lang.SecurityException: not today" ;;
*"cmd_name switch_modem_log_mode_2"*) echo $name >> $t/am.log; rm -f $t/memory ;;
# The app's own command gives nothing for a modem whose image has no section of that name; the daemon lays out the one asked for by name,
# in two parts ("part" stops after the first).
*"cmd_name extract_filter_file,"*) to=${name#*,}; section=${to%%,*}; to=${to#*,}
  echo "$section ${to%/*}" >> $t/section.log
  if [ -f $t/section ] && [ "$section" = md1_filter ] && [ -d $t/menu ]; then
    half=$(($(stat -c %s $d/default.bin) / 2)); head -c $half $d/default.bin > $t/menu/${to##*/}
    [ -f $t/part ] || { sleep 3; tail -c +$((half + 1)) $d/default.bin >> $t/menu/${to##*/}; }
  fi ;;
*"cmd_name extract_default_filter_file"*) echo extract >> $t/extract.log; mkdir -p $t/menu
  if [ -f $t/older ]; then cp $d/default.bin $t/menu/${p}_Default.bin; elif [ -f $t/named ]; then cp $d/moderate.bin $t/menu/${p}1_Moderate.bin; fi ;;
*"cmd_target EfiraLog/Efira/Log/Sync"*) echo "bridge $*" >> $t/bridge.log
  if [ -f $t/appbridge ] && [ -f $d/$CASE/EfiraLog_dynamic.ds ] && [ -f $d/$CASE/bridge/.sync.sh ]; then
    sh $d/$CASE/bridge/.sync.sh
  fi ;;
*"cmd_name execute_dynamic_settings_command_CLICK"*) echo "dynamic $*" >> $t/auto.log
  if [ ! -f $t/noauto ] && [ -f $t/EfiraAuto_dynamic.ds ] && [ -f $t/.efira_filter_path ]; then
    echo "ds $(stat -c %s $t/EfiraAuto_dynamic.ds)" >> $t/auto.log
    cp $t/.efira_filter_path $t/auto_payload
    cat $t/.efira_filter_path > $t/log_config/filter_config
  fi ;;
esac
AM
# "-d -T <seconds> …" or "-d -t <lines> …" of what the daemon told.
cat > "$out/logcat" <<'LOGCAT'
#!/system/bin/sh
f=${0%/*}/$CASE/dm/logcat
[ -f ${0%/*}/$CASE/hangs ] && exec sleep 20
case "$2" in -T) awk -v t="$3" '$1 + 0 >= t + 0' $f ;; *) cat $f ;; esac 2>/dev/null
LOGCAT
adb shell "rm -rf $d; mkdir $d" </dev/null
adb push -q "$out/helper" "$out/helper0" "$out/helper1" "$out/fake_emd" "$out/am" "$out/logcat" "$out"/c.?? "$out/report" "$out"/*.muxz "$out"/*.head "$out"/*.bin "$out"/*.EDB "$out/sizes" "$out/second" "$out"/s.? "$out"/s.?? "$out"/top* "$out"/said-* "$d/"
adb shell "chmod 755 $d/helper $d/helper0 $d/helper1 $d/fake_emd $d/am $d/logcat; cd $d; for h in *.head; do for f in a b ask full inject; do
  { cat \$h; tail -c +\$((\$(stat -c %s \$h) + 1)) \$f.muxz; } > \$f\${h%.head}.muxz; done; done" </dev/null
python3 -I "$here/follow.py" run "$out" "$d" ${serial:+"$serial"}
