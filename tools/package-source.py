"""Create a clean, redistributable source archive from Git-tracked files only."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import json, subprocess

root = Path(__file__).resolve().parent.parent
version = json.loads((root / "desktop" / "package.json").read_text(encoding="utf-8"))["version"]
output = root / "dist" / f"DroidVideo-{version}-Source.zip"
output.parent.mkdir(exist_ok=True)

tracked = subprocess.check_output(["git", "ls-files"], cwd=root, text=True, encoding="utf-8").splitlines()
with ZipFile(output, "w", compression=ZIP_DEFLATED) as archive:
    for rel in sorted(tracked):
        item = root / rel
        if item.is_file() and item.name not in {"local.properties", ".env"} and item.suffix not in {".log", ".jks", ".keystore", ".pdb", ".obj", ".lib", ".exp", ".ilk"}:
            archive.write(item, rel)
print(output)
