#!/bin/bash -eu
# OSS-Fuzz build for projects/archivekodec: the Jazzer harnesses of fuzz/src, one fuzz target
# per archive format and per decoder, as `scripts/fuzz.py list` names them.

# scripts/fuzz.py builds the core's JVM jars with the repository's ./kotlin launcher, compiles
# the harnesses and prints the class path they run on.
CLASSPATH_LIST=$(python3 scripts/fuzz.py classpath)
mkdir -p "$OUT/lib" "$OUT/classes"
RUNTIME_CLASSPATH=""
IFS=':' read -ra ENTRIES <<< "$CLASSPATH_LIST"
for entry in "${ENTRIES[@]}"; do
  if [[ -d "$entry" ]]; then
    cp -r "$entry/." "$OUT/classes/"
  else
    cp "$entry" "$OUT/lib/"
    RUNTIME_CLASSPATH="$RUNTIME_CLASSPATH\$this_dir/lib/$(basename "$entry"):"
  fi
done
RUNTIME_CLASSPATH="${RUNTIME_CLASSPATH}\$this_dir/classes:\$this_dir"

write_target() {
  local name=$1 class=$2 property=$3
  cat > "$OUT/$name" <<SCRIPT
#!/bin/bash
# LLVMFuzzerTestOneInput: marks this script as a fuzz target for OSS-Fuzz.
this_dir=\$(dirname "\$0")
if [[ "\$@" =~ (^| )-runs=[0-9]+(\$| ) ]]; then
  mem_settings='-Xmx1900m:-Xss900k'
else
  mem_settings='-Xmx2048m:-Xss1024k'
fi
LD_LIBRARY_PATH="$JVM_LD_LIBRARY_PATH":\$this_dir \\
\$this_dir/jazzer_driver --agent_path=\$this_dir/jazzer_agent_deploy.jar \\
  --cp=$RUNTIME_CLASSPATH \\
  --target_class=$class \\
  --instrumentation_includes=io.github.yuroyami.archivekodec.** \\
  --jvm_args="\$mem_settings:$property" \\
  \$@
SCRIPT
  chmod +x "$OUT/$name"
}

# Every target the nightly workflow fuzzes: archive-any, then archive-<format>, codec-<id> and stream-<format>.
python3 scripts/fuzz.py list --skip-build | python3 -c '
import json, sys
for target in json.load(sys.stdin)["include"]:
    print(target["target"], target["id"])
' | while read -r kind id; do
  if [[ "$kind" == "archive" ]]; then
    if [[ "$id" == "any" ]]; then
      write_target archive_any_fuzzer ArchiveFuzzer "-Dfuzz.format=any"
    else
      write_target "archive_${id}_fuzzer" ArchiveFuzzer "-Dfuzz.format=$id"
    fi
  elif [[ "$kind" == "stream" ]]; then
    write_target "stream_${id}_fuzzer" StreamReaderFuzzer "-Dfuzz.format=$id"
  else
    write_target "codec_${id}_fuzzer" CodecFuzzer "-Dfuzz.codec=$id"
  fi
done
