"""Read only SQLite schema B-tree pages through existing docker exec access.
No packages, files, containers, DB writes or account-record queries are created.
"""
import json, sqlite3, struct, subprocess
CONTAINER='spdvpn-api-1'
PATH='/app/data/premium.sqlite'
def read(offset,count):
    result=subprocess.run(['docker','exec',CONTAINER,'dd','if='+PATH,'bs=1','skip='+str(offset),'count='+str(count),'status=none'],capture_output=True,timeout=10)
    if result.returncode:raise RuntimeError('SCHEMA_READ_UNAVAILABLE')
    return result.stdout
header=read(0,100)
if header[:16]!=b'SQLite format 3\0':raise RuntimeError('NOT_SQLITE')
size=int.from_bytes(header[16:18],'big');size=65536 if size==1 else size
pages=int.from_bytes(header[28:32],'big')
if not 1<=pages<=16384 or pages*size>64*1024*1024:raise RuntimeError('SCHEMA_INSPECTION_LIMIT')
buffer=bytearray(pages*size);seen=set()
def integer(data,offset):return int.from_bytes(data[offset:offset+4],'big')
def varint(data,pos):
    value=0
    for i in range(9):
        b=data[pos+i]
        if i==8:return (value<<8)|b,pos+9
        value=(value<<7)|(b&127)
        if b<128:return value,pos+i+1
    raise RuntimeError('INVALID_SCHEMA_VARINT')
def page(number):
    if number<1 or number>pages or len(seen)>128:raise RuntimeError('SCHEMA_PAGE_LIMIT')
    data=read((number-1)*size,size)
    if len(data)!=size:raise RuntimeError('INCOMPLETE_SCHEMA_PAGE')
    buffer[(number-1)*size:number*size]=data;seen.add(number);return data

def walk(number):
    if number in seen:return
    data=page(number);start=100 if number==1 else 0;kind=data[start];count=int.from_bytes(data[start+3:start+5],'big')
    if kind==5:
        walk(integer(data,start+8))
        for i in range(count):
            pos=int.from_bytes(data[start+12+2*i:start+14+2*i],'big');walk(integer(data,pos))
    elif kind==13:
        usable=size-header[20];maximum=usable-35;minimum=((usable-12)*32//255)-23
        for i in range(count):
            pos=int.from_bytes(data[start+8+2*i:start+10+2*i],'big');payload,pos=varint(data,pos);_,pos=varint(data,pos)
            if payload>maximum:
                candidate=minimum+(payload-minimum)%(usable-4);local=candidate if candidate<=maximum else minimum
                overflow=integer(data,pos+local)
                while overflow:
                    if overflow in seen:raise RuntimeError('SCHEMA_OVERFLOW_LOOP')
                    overflow=integer(page(overflow),0)
    else:raise RuntimeError('UNEXPECTED_SCHEMA_PAGE_TYPE')
walk(1)
if read(0,100)!=header:raise RuntimeError('DATABASE_HEADER_CHANGED_RETRY')
with sqlite3.connect(':memory:') as db:
    db.deserialize(bytes(buffer));db.execute('PRAGMA query_only=ON')
    names=[r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
    schema={name:[{'name':r[1],'type':r[2],'notnull':r[3],'pk':r[5]} for r in db.execute('PRAGMA table_info("'+name.replace('"','""')+'")')] for name in names}
    print(json.dumps({'scope':'schema_pages_only_no_account_rows','schemaPagesRead':len(seen),'userVersion':db.execute('PRAGMA user_version').fetchone()[0],'schema':schema}))
