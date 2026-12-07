"""Disposable Docker validation. No production targets, accounts or Firebase delivery."""
import concurrent.futures, json, subprocess, time, urllib.request, urllib.error, uuid
from pathlib import Path

BASE='http://127.0.0.1:18087'
ROOT=Path(__file__).resolve().parents[2]
EVIDENCE=ROOT / 'build' / 'phase27-evidence'
COMPOSE=['docker','--context','desktop-linux','compose','-p','spdvpn-phase27-qa','-f',str(ROOT/'tools/phase27/compose.local.yaml')]
checks={};cookie=None;csrf=None

def record(name,value):
    checks[name]=bool(value);print(name+'='+str(bool(value)).lower(),flush=True)
    if not value:raise RuntimeError('VALIDATION_CHECK_FAILED')

def call(method,path,body=None,key=None,authorization=None,admin=False,origin=BASE):
    headers={'Content-Type':'application/json','Origin':origin}
    if key:headers['X-Installation-Key']=key
    if authorization:headers['Authorization']='Bearer '+authorization
    if admin and cookie:headers['Cookie']=cookie
    if admin and csrf and method!='GET':headers['X-CSRF-Token']=csrf
    req=urllib.request.Request(BASE+path,data=None if body is None else json.dumps(body).encode(),headers=headers,method=method)
    try:response=urllib.request.urlopen(req,timeout=30)
    except urllib.error.HTTPError as error:response=error
    raw=response.read(2*1024*1024)
    try:data=json.loads(raw)
    except Exception:data={}
    return response.status,data,response.headers

def wait_api():
    end=time.monotonic()+60
    while time.monotonic()<end:
        try:
            if call('GET','/health/live')[0]==200:return
        except Exception:pass
        time.sleep(.5)
    raise RuntimeError('QA_STARTUP_TIMEOUT')

def docker(args,overlay=False):
    command=COMPOSE+(['-f',str(ROOT/'tools/phase27/compose.test-only.yaml')] if overlay else [])+args
    result=subprocess.run(command,stdin=subprocess.DEVNULL,capture_output=True,text=True,timeout=90)
    if result.returncode:raise RuntimeError('QA_DOCKER_OPERATION_FAILED')
    return result.stdout

def snapshot(source,destination,overlay=True):
    output=docker(['exec','-T','fixture','java','-cp','/app/app.jar:/qa/qa-tools.jar','spd.qa.SQLiteSnapshot',source,destination],overlay)
    # JVM startup diagnostics are stderr; stdout contains only sanitized metadata.
    return json.loads(output)

try:
    wait_api()
    record('catalog_legacy_route',call('GET','/v1/servers?protocol=UDP&limit=5')[0]==200)
    record('product_legacy_route',call('GET','/v1/product')[0]==200)
    record('bootstrap_legacy_route',call('GET','/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1')[0]==200)
    record('admin_unauthenticated_rejected',call('GET','/admin/api/users')[0]==401)
    code,login,headers=call('POST','/admin/api/login',{'username':'local-qa','password':'local-only-validation-password'})
    record('container_admin_login',code==200)
    cookie=headers['Set-Cookie'].split(';')[0];csrf=login['data']['csrfToken']
    record('admin_users_and_plans',call('GET','/admin/api/users',admin=True)[0]==200 and call('GET','/admin/api/plans',admin=True)[0]==200)
    legacy={'token':'synthetic_qa_registration_token_123456','installationId':str(uuid.uuid4()),'platform':'ANDROID_DIRECT','appVersionCode':1,'appVersionName':'1.0','notificationsAllowed':True}
    record('malformed_registration_400',call('POST','/v1/app/push-tokens/register',{})[0]==400)
    record('malformed_deletion_400',call('POST','/v1/app/push-tokens/delete',{})[0]==400)
    record('push_disabled_registration_503',call('POST','/v1/app/push-tokens/register',legacy)[0]==503)
    record('push_disabled_deletion_503',call('POST','/v1/app/push-tokens/delete',legacy)[0]==503)
    docker(['exec','-T','api','test','!','-e','/app/data/push/operations.sqlite'])
    record('push_disabled_operations_db_absent',True)
    record('push_disabled_enrollment_503',call('POST','/v1/app/installations/enroll',{'notificationsAllowed':True})[0]==503)
    code,created,_=call('POST','/admin/api/users',{'username':'qa-member','password':'synthetic-member-password-123','planId':'MONTH_1'},admin=True)
    # Existing account creation requires an idempotency header.
    if code==400:
        headers={'Content-Type':'application/json','Origin':BASE,'Cookie':cookie,'X-CSRF-Token':csrf,'Idempotency-Key':str(uuid.uuid4())}
        req=urllib.request.Request(BASE+'/admin/api/users',data=json.dumps({'username':'qa-member','password':'synthetic-member-password-123','planId':'MONTH_1'}).encode(),headers=headers,method='POST')
        with urllib.request.urlopen(req,timeout=30) as response:code=response.status;created=json.load(response)
    record('account_creation_contract',code==202)
    account=created['data']['id'];end=time.monotonic()+45
    while time.monotonic()<end:
        _,user,_=call('GET','/admin/api/users/'+account,admin=True)
        if user.get('data',{}).get('syncState')=='SYNCED':break
        time.sleep(.5)
    record('synthetic_upstream_sync',user.get('data',{}).get('syncState')=='SYNCED')
    code,tokens,_=call('POST','/v1/account/login',{'username':'qa-member','password':'synthetic-member-password-123'})
    record('premium_login_contract',code==200 and tokens['data']['profile']['status']=='ACTIVE')
    access=tokens['data']['accessToken'];refresh=tokens['data']['refreshToken']
    record('premium_profile_contract',call('GET','/v1/account/me',authorization=access)[0]==200)
    record('announcement_admin_contract',call('POST','/admin/api/announcements',{'title':'Disposable QA notice','message':'Synthetic content only','severity':'INFO'},admin=True)[0]==200)
    beat={'sessionId':str(uuid.uuid4()),'installationId':str(uuid.uuid4()),'platform':'ANDROID_DIRECT','appVersionCode':1,'appVersionName':'1.0','protocol':'OPENVPN_UDP','connectedAtEpochMillis':int(time.time()*1000)}
    record('heartbeat_legacy_contract',call('POST','/v1/app/presence/heartbeat',beat)[0]==200)
    record('disconnect_legacy_contract',call('POST','/v1/app/presence/disconnect',{'sessionId':beat['sessionId']})[0]==200)
    docker(['up','-d','--no-build','--force-recreate'],overlay=True);wait_api()
    record('account_persists_after_recreate',call('GET','/admin/api/users/'+account,admin=True)[0]==200)
    record('session_persists_after_recreate',call('GET','/v1/account/me',authorization=access)[0]==200)
    code,ops,_=call('GET','/admin/api/operations?days=7',admin=True)
    record('test_only_mode_active',code==200 and ops['data']['deliveryMode']=='TEST_ONLY')
    record('authoritative_subscription_total',ops['data']['activeSubscriptions']==1)
    record('ga4_missing_not_zero',ops['data']['analytics']['status']=='UNAVAILABLE' and ops['data']['analytics'].get('dailyActiveUsers') is None)
    record('consent_required_for_issuance',call('POST','/v1/app/installations/enroll',{})[0]==400)
    code,issued,_=call('POST','/v1/app/installations/enroll',{'notificationsAllowed':True})
    record('server_issuance',code==200)
    identity=issued['data'];registration={**legacy,'installationId':identity['installationId'],'tier':'PREMIUM'}
    record('missing_proof_rejected',call('POST','/v1/app/push-tokens/register',registration)[0]==401)
    record('registration_with_server_proof',call('POST','/v1/app/push-tokens/register',registration,key=identity['credential'])[0]==200)
    record('wrong_proof_cannot_revoke',call('POST','/v1/app/push-tokens/delete',registration,key='x'*43)[0]==403)
    record('consent_revocation',call('POST','/v1/app/push-tokens/register',{**registration,'notificationsAllowed':False},key=identity['credential'],authorization='expired-synthetic-session')[0]==200)
    record('re_registration',call('POST','/v1/app/push-tokens/register',registration,key=identity['credential'],authorization=access)[0]==200)
    # A draft only; no pairing or notification send API is invoked.
    code,_,_=call('POST','/admin/api/notifications',{'title':'Disposable QA draft','message':'No sending during validation','audience':'PREMIUM'},admin=True)
    record('draft_only_saved',code==201)
    record('no_notification_jobs',call('GET','/admin/api/push/history',admin=True)[1]['data']==[])
    first=snapshot('/app/data/premium.sqlite','/app/data/account-backup.sqlite')
    second=snapshot('/app/data/push/operations.sqlite','/app/data/operations-backup.sqlite')
    restored=snapshot('/app/data/account-backup.sqlite','/app/data/account-restored.sqlite')
    record('consistent_backup_and_restore',first['integrityOk'] and second['integrityOk'] and restored['integrityOk'] and first['aggregateCounts']==restored['aggregateCounts'])
    record('account_schema_stays_one',first['userVersion']==1)
    record('operations_migrates_to_two',second['operationsSchema']==2)
    EVIDENCE.joinpath('backup-rehearsal.json').write_text(json.dumps({'accountSnapshot':first,'operationsSnapshot':second,'restoredAccount':restored},indent=2)+'\n')
    # Restore rehearsal uses a separate disposable account DB, never overwrites the live source.
    restore=ROOT/'tools/phase27/compose.restore.yaml'
    restore.write_text('services:\n  api:\n    environment:\n      SPD_DATABASE_PATH: /app/data/account-restored.sqlite\n')
    original=COMPOSE[:]
    COMPOSE+=['-f',str(ROOT/'tools/phase27/compose.test-only.yaml'),'-f',str(restore)]
    docker(['up','-d','--no-build','--force-recreate']);wait_api()
    record('restored_database_serves_existing_account',call('GET','/admin/api/users/'+account,admin=True)[0]==200)
    record('restored_database_preserves_session',call('GET','/v1/account/me',authorization=access)[0]==200)
    record('revoke_after_restore',call('POST','/v1/app/push-tokens/delete',registration,key=identity['credential'])[0]==200)
    code,_,_=call('POST','/v1/account/refresh',{'refreshToken':refresh});record('legacy_refresh_contract',code==200)
    # Small bounded read workload. This is not production capacity certification.
    start=time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        status=list(pool.map(lambda _:call('GET','/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1')[0],range(40)))
    record('bounded_read_smoke',all(code==200 for code in status))
    checks['boundedReadSeconds']=round(time.monotonic()-start,3)
    checks['notificationsSent']=False
    EVIDENCE.joinpath('local-container-checks.json').write_text(json.dumps(checks,indent=2)+'\n')
except Exception as error:
    checks['failureCode']=str(error) if str(error) in ['VALIDATION_CHECK_FAILED','QA_STARTUP_TIMEOUT','QA_DOCKER_OPERATION_FAILED'] else type(error).__name__
    EVIDENCE.joinpath('local-container-checks.json').write_text(json.dumps(checks,indent=2)+'\n')
    print('LOCAL_CONTAINER_VALIDATION_FAILED_REDACTED',flush=True);raise SystemExit(1)
