"""Consistent read-only source snapshot to a NEW protected destination. No overwrite restore."""
import argparse, hashlib, json, os, sqlite3
from pathlib import Path

parser=argparse.ArgumentParser()
parser.add_argument('source',type=Path)
parser.add_argument('destination',type=Path)
args=parser.parse_args()
source=args.source.resolve(strict=True);target=args.destination.absolute()
if not source.is_file() or target.exists() or target.is_symlink() or source==target:
    raise SystemExit('UNSAFE_BACKUP_PATH')
if not target.parent.is_dir():raise SystemExit('CREATE_PROTECTED_BACKUP_DIRECTORY_FIRST')
fd=os.open(target,os.O_WRONLY|os.O_CREAT|os.O_EXCL|getattr(os,'O_NOFOLLOW',0),0o600);os.close(fd)
try:
    with sqlite3.connect(source.as_uri()+'?mode=ro',uri=True,timeout=5) as src,sqlite3.connect(target) as dst:
        src.execute('PRAGMA query_only=ON')
        src.backup(dst,pages=128,sleep=.1)
        ok=dst.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
        version=dst.execute('PRAGMA user_version').fetchone()[0]
    if not ok:raise RuntimeError('BACKUP_INTEGRITY_FAILED')
    info=source.stat()
    if os.geteuid()==0:os.chown(target,info.st_uid,info.st_gid)
    os.chmod(target,0o600)
    print(json.dumps({'consistentSnapshot':True,'integrityOk':True,'userVersion':version,'bytes':target.stat().st_size,'sha256':hashlib.sha256(target.read_bytes()).hexdigest()}))
except Exception:
    # Keep a partial destination for operator inspection; never overwrite/delete unrelated files.
    raise SystemExit('BACKUP_FAILED_REDACTED_NEW_DESTINATION_REQUIRED')
