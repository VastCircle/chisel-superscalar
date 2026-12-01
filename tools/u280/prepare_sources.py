#!/usr/bin/env python3
"""Snapshot current RTL for FireSim without overwriting the old Chipyard export."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil


ROOT = Path(__file__).resolve().parents[2]
DEST = ROOT / "build/u280-current-generator"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="check snapshot freshness without changing it")
    args = parser.parse_args()
    if args.check:
        manifest_path = DEST / "source-manifest.json"
        if not manifest_path.exists():
            raise SystemExit("No source snapshot; run bash tools/u280/run.sh prepare")
        manifest = json.loads(manifest_path.read_text())["source_sha256"]
        current = set()
        for directory in [
            ROOT / "src/main/scala/superscalar",
            ROOT / "Utility/src/main/scala/utility",
            ROOT / "generators/superscalar/src/main/scala/superscalar/generator/system",
        ]:
            current.update(str(p.relative_to(ROOT)) for p in directory.rglob("*.scala"))
        current.update("src/main/scala/soc/bus/tilelink/" + name
                       for name in ["SSTileLink.scala", "TLMasterBundleBridge.scala"])
        changed = sorted(current.symmetric_difference(manifest))
        changed += [name for name in sorted(current.intersection(manifest))
                    if hashlib.sha256((ROOT / name).read_bytes()).hexdigest() != manifest[name]]
        if changed:
            raise SystemExit("Source snapshot is stale; run bash tools/u280/run.sh prepare:"
                             + chr(10) + chr(10).join(changed))
        print(f"Source snapshot is current ({len(manifest)} Scala files)")
        return
    DEST.mkdir(parents=True, exist_ok=True)
    source_dir = DEST / "src/main/scala"
    if source_dir.exists():
        # Only remove the generated snapshot owned by this script.
        if not (DEST / "source-manifest.json").exists():
            raise SystemExit(f"Refusing to replace unmarked directory: {source_dir}")
        shutil.rmtree(source_dir)
    mappings = [
        (ROOT / "src/main/scala/superscalar", source_dir / "superscalar"),
        (ROOT / "Utility/src/main/scala/utility", source_dir / "utility"),
        (ROOT / "generators/superscalar/src/main/scala/superscalar/generator/system",
         source_dir / "superscalar/generator/system"),
    ]
    manifest = {}
    for src, dst in mappings:
        for path in sorted(src.rglob("*.scala")):
            target = dst / path.relative_to(src)
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, target)
            manifest[str(path.relative_to(ROOT))] = hashlib.sha256(path.read_bytes()).hexdigest()
    for name in ["SSTileLink.scala", "TLMasterBundleBridge.scala"]:
        src = ROOT / "src/main/scala/soc/bus/tilelink" / name
        dst = source_dir / "bus/tilelink" / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        manifest[str(src.relative_to(ROOT))] = hashlib.sha256(src.read_bytes()).hexdigest()

    # The existing compatibility bundles gate endpoint creation with enableDifftest.
    # Select those bundles only in this snapshot, leaving NEMU imports unchanged.
    adapted = []
    for path in sorted((source_dir / "superscalar").rglob("*.scala")):
        original = path.read_text()
        updated = original.replace("import difftest._", "import superscalar.difftest._")
        if original != updated:
            path.write_text(updated)
            adapted.append(str(path.relative_to(source_dir)))
    compat = source_dir / "superscalar/difftest/DifftestCompat.scala"
    with compat.open("a") as stream:
        stream.write('''
// Current ROB uses commit-data bundles even when the endpoint is disabled.
class DiffCommitData extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffCommitData"
  val index = UInt(8.W)
  val valid = Bool()
  val data = UInt(64.W)
}
''')
    result = {"source_sha256": manifest, "adapted_imports": adapted,
              "compat_additions": ["DiffCommitData"], "source_root": str(ROOT)}
    (DEST / "source-manifest.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"Prepared {len(manifest)} current Scala sources at {source_dir}")
    print(f"Difftest imports adapted in: {', '.join(adapted)}")


if __name__ == "__main__":
    main()
