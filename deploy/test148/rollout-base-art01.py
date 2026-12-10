"""BAR 共享测试入口的准备、切换和原容器回退；准备阶段不停止常驻服务或修改业务库。"""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import subprocess
import time
import urllib.request
from server_support import mysql_command, file_sha256

ROOT = Path('/opt/wx/editor-test148')
STAGE = ROOT / 'base-art01-rollout-20261209'
SERVICE = 'wx-editor-dimensions'
READY = 'wx-editor-dimensions-baseart-ready'
OLD = 'wx-editor-dimensions-before-baseart01'
CANDIDATE_SHA = 'a98041316af688c90451377b5f998df28d40461fcfb0b07b74e4aa9858359100'
MIGRATION_SHA = 'ba16abc4d912f8a160f36e58f16cf557cd8af4cd0ce9fc23db6eb3430084ba6e'


def run(*args):
    return subprocess.check_output(args).decode().strip()


def inspect(name):
    return json.loads(run('docker', 'inspect', name))[0]


def sql(query):
    result = subprocess.run(mysql_command('wx_editor') + ['-N', '-B', '-r'],
                            input=query.encode(), capture_output=True)
    if result.returncode:
        # 数据库原始错误可能带值，只在受限目录保存，终端只报失败类型。
        (STAGE / 'mysql-error.private').write_bytes(result.stderr)
        raise RuntimeError('MySQL 执行失败，详情仅保存在服务器受限目录')
    return result.stdout.decode().strip()


def record(name, value):
    (STAGE / name).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


def healthy():
    for _ in range(45):
        try:
            with urllib.request.urlopen('http://127.0.0.1:48092/actuator/health', timeout=2) as response:
                if json.load(response).get('status') == 'UP':
                    return
        except Exception:
            pass
        time.sleep(2)
    raise RuntimeError('共享三维入口健康检查未通过')


def prepare():
    if STAGE.exists():
        raise RuntimeError('上线准备目录已存在，请读取原回执，不重复创建')
    old = inspect(SERVICE)
    if not old['State']['Running'] or old['HostConfig']['NetworkMode'] != 'host':
        raise RuntimeError('常驻服务状态或网络与已核实基线不符')
    mounts = {item['Destination']: item for item in old['Mounts']}
    source = ROOT / 'base-art01-candidate/dimensions.jar'
    verification = json.loads((ROOT / 'base-art01-candidate/verification.json').read_text())
    if file_sha256(source) != CANDIDATE_SHA or not verification['passed'] or len(verification['checks']) != 90:
        raise RuntimeError('最终程序摘要或候选 90 项回执不匹配')
    STAGE.mkdir(mode=0o700)
    record('original-container.private.json', old)
    config = Path(mounts['/opt/wx/application.yaml']['Source'])
    migration = ROOT / 'base-art01-candidate/migration.sql'
    if file_sha256(migration) != MIGRATION_SHA:
        raise RuntimeError('必须使用已通过 MySQL 演练并包含平台约束修正的最终迁移')
    if sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='wx_editor' AND table_name LIKE 'wx_3d_art_%'") != '0':
        raise RuntimeError('共享库已有新表，须先核对实际迁移状态')
    import shutil
    shutil.copy2(source, STAGE / 'dimensions.jar')
    shutil.copy2(config, STAGE / 'application.before.private.yaml')
    shutil.copy2(migration, STAGE / 'migration.sql')
    (STAGE / 'ready-check.before.sql').write_text(sql("SELECT CHECK_CLAUSE FROM information_schema.check_constraints WHERE CONSTRAINT_SCHEMA='wx_editor' AND CONSTRAINT_NAME='ck_dim3d_resource_ready'"))
    # 不读取旧脚本假定的 jars 路径，直接记录实际运行容器和实际挂载源。
    (STAGE / 'environment.private').write_text('\n'.join(old['Config']['Env']) + '\n')
    uid = int(run('docker', 'exec', SERVICE, 'id', '-u'))
    gid = int(run('docker', 'exec', SERVICE, 'id', '-g'))
    os.chown(STAGE, uid, gid)
    os.chmod(STAGE, 0o750)
    os.chown(STAGE / 'dimensions.jar', uid, gid)
    os.chmod(STAGE / 'dimensions.jar', 0o440)
    # 预先创建停止状态候选，验证镜像、挂载和参数；此时不占端口、不注册发现。
    command = ['docker', 'create', '--name', READY, '--network', 'host', '--restart', 'unless-stopped',
               '--memory', str(old['HostConfig']['Memory']), '--entrypoint', 'java',
               '--env-file', str(STAGE / 'environment.private')]
    for item in old['Mounts']:
        if item['Destination'] in ('/opt/wx/app.jar', '/opt/wx/extracted'):
            continue
        command += ['-v', item['Source'] + ':' + item['Destination'] + (':ro' if not item['RW'] else '')]
    command += ['-v', str(STAGE / 'dimensions.jar') + ':/opt/wx/app.jar:ro', old['Config']['Image'],
                '-Xms128m', '-Xmx1024m', '-jar', '/opt/wx/app.jar',
                '--spring.config.location=file:/opt/wx/application.yaml', '--dim3d.resource.batch-enabled=true']
    run(*command)
    # 保存独立受限重建配置；未来重建前须保留现容器并刷新身份台账，不直接覆盖同名容器。
    volumes=[item['Source']+':'+item['Destination']+(':ro' if not item['RW'] else '') for item in old['Mounts']
             if item['Destination'] not in ('/opt/wx/app.jar','/opt/wx/extracted')]
    volumes.append(str(STAGE/'dimensions.jar')+':/opt/wx/app.jar:ro')
    record('compose.private.json',{'services':{'dimensions':{'container_name':SERVICE,'image':old['Config']['Image'],
        'network_mode':'host','restart':'unless-stopped','mem_limit':old['HostConfig']['Memory'],
        'env_file':str(STAGE/'environment.private'),'volumes':volumes,
        'entrypoint':['java','-Xms128m','-Xmx1024m','-jar','/opt/wx/app.jar',
                      '--spring.config.location=file:/opt/wx/application.yaml','--dim3d.resource.batch-enabled=true']}}})
    report = {'status': 'PREPARED', 'serviceUnchanged': inspect(SERVICE)['Id'] == old['Id'],
              'database': 'wx_editor', 'oldResourceCount': int(sql('SELECT COUNT(*) FROM wx_3d_resource')),
              'oldContainerId': old['Id'], 'readyContainerId': inspect(READY)['Id'],
              'candidateSha256': CANDIDATE_SHA, 'originalConfigSha256': file_sha256(config),
              'migrationSha256': file_sha256(STAGE / 'migration.sql'),
              'migrationApplied': False, 'readyRunning': inspect(READY)['State']['Running'],
              'rollback': '停止新容器，恢复保留的原容器；新增结构和内容保留，不自动删表或覆盖业务库'}
    record('prepared.json', report)
    print(json.dumps(report, ensure_ascii=False))


def rollback():
    # 原容器从未重建，包含旧实际挂载、环境和运行入口；不调用历史 metabase 回退。
    old = inspect(OLD)
    prepared = json.loads((STAGE / 'prepared.json').read_text())
    if old['Id'] != prepared['oldContainerId']:
        raise RuntimeError('原容器身份不符，停止自动回退')
    current = inspect(SERVICE)
    if current['Id'] != prepared['readyContainerId']:
        raise RuntimeError('当前容器不是本次候选，停止自动回退')
    run('docker', 'stop', '-t', '30', SERVICE)
    run('docker', 'rename', SERVICE, READY)
    run('docker', 'rename', OLD, SERVICE)
    run('docker', 'start', SERVICE)
    healthy()
    record('rollback.json', {'status': 'ROLLED_BACK', 'oldContainerRestored': inspect(SERVICE)['Id'] == old['Id'],
                             'schemaAndNewContentRetained': True, 'physicalObjectsDeleted': False})


def apply():
    prepared = json.loads((STAGE / 'prepared.json').read_text())
    if (STAGE / 'deployment.json').exists() or (STAGE / 'database-before.sql').exists():
        raise RuntimeError('本次切换已开始，必须读取原执行状态，禁止重复执行迁移')
    old = inspect(SERVICE)
    config = next(item['Source'] for item in old['Mounts'] if item['Destination'] == '/opt/wx/application.yaml')
    if old['Id'] != prepared['oldContainerId'] or file_sha256(config) != prepared['originalConfigSha256']:
        raise RuntimeError('共享服务或配置已经变化，须重新评审准备包')
    if file_sha256(STAGE / 'dimensions.jar') != CANDIDATE_SHA or file_sha256(STAGE / 'migration.sql') != MIGRATION_SHA or prepared['migrationSha256'] != MIGRATION_SHA:
        raise RuntimeError('准备包内容被改变，禁止切换')
    report = {'status': 'STARTED', 'candidateSha256': CANDIDATE_SHA,
              'startedAt': datetime.datetime.now(datetime.timezone.utc).isoformat()}
    record('deployment.json', report)
    run('docker', 'stop', '-t', '30', SERVICE)
    old_renamed = False
    renamed = False
    try:
        # 停止写入后重新取得一致性全库备份；不从备份覆盖运行库，不删除共享数据。
        with (STAGE / 'database-before.sql').open('wb') as stream:
            subprocess.run(mysql_command('wx_editor', dump=True), stdout=stream, stderr=subprocess.PIPE, check=True)
        report['databaseBackupSha256'] = file_sha256(STAGE / 'database-before.sql')
        original_rows={table:hashlib.sha256(sql('SELECT * FROM '+table+' ORDER BY id').encode()).hexdigest()
                       for table in ('wx_3d_resource','wx_3d_model')}
        record('original-row-digests.json',original_rows)
        sql((STAGE / 'migration.sql').read_text())
        report['migrationApplied'] = True
        report['originalRowsUnchanged']=all(hashlib.sha256(sql('SELECT * FROM '+table+' ORDER BY id').encode()).hexdigest()==digest
                                            for table,digest in original_rows.items())
        if not report['originalRowsUnchanged']:
            raise RuntimeError('迁移后原资源或目录记录不一致，禁止启动新写入')
        run('docker', 'rename', SERVICE, OLD)
        old_renamed = True
        run('docker', 'rename', READY, SERVICE)
        renamed = True
        run('docker', 'start', SERVICE)
        healthy()
        report.update(status='DEPLOYED', activeContainerId=inspect(SERVICE)['Id'],
                      originalConfigUnchanged=file_sha256(config) == prepared['originalConfigSha256'])
    except Exception as error:
        report.update(status='FAILED', errorType=type(error).__name__)
        if renamed:
            rollback()
            report['status'] = 'ROLLED_BACK'
        else:
            # DDL 自动提交；若恰在删除旧 CHECK 后失败，先恢复原完整约束，再恢复旧应用。
            exists=sql("SELECT COUNT(*) FROM information_schema.check_constraints WHERE CONSTRAINT_SCHEMA='wx_editor' AND CONSTRAINT_NAME='ck_dim3d_resource_ready'")
            if exists=='0':
                clause=(STAGE/'ready-check.before.sql').read_text()
                if not clause:
                    raise RuntimeError('原约束快照为空，保留停写状态等待处理')
                sql('ALTER TABLE wx_3d_resource ADD CONSTRAINT ck_dim3d_resource_ready CHECK ('+clause+')')
            if old_renamed:
                run('docker','rename',OLD,SERVICE)
            run('docker', 'start', SERVICE)
            healthy()
        raise
    finally:
        record('deployment.json', report)
    print(json.dumps(report, ensure_ascii=False))


if __name__ == '__main__':
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    parser.add_argument('phase', choices=['prepare', 'apply', 'rollback'])
    globals()[parser.parse_args().phase]()
