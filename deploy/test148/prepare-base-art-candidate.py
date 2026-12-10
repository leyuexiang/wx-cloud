"""创建全新空结构库与回环候选服务；不替换常驻容器、程序、配置或业务数据。"""
from pathlib import Path
import hashlib
import json
import os
import re
import shutil
import socket
import subprocess
import time
import urllib.request
from server_support import mysql_command

ROOT = Path('/opt/wx/editor-test148')


def run(*command):
    return subprocess.check_output(command).decode().strip()


def sql(database, query):
    result = subprocess.run(mysql_command(database) + ['-N', '-B', '-r'], input=query.encode(), capture_output=True)
    if result.returncode:
        raise RuntimeError(result.stderr.decode())
    return result.stdout.decode().strip()


def main():
    os.umask(0o077)
    staging = ROOT / 'base-art01-candidate'
    identity = json.loads((staging / 'input.json').read_text())
    database, port = identity['database'], identity['port']
    if not re.fullmatch(r'wx_base_art01_test_[0-9a-f]{12}', database) or port != 48294:
        raise RuntimeError('候选数据库或端口超出约定')
    if sql(None, "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='" + database + "';") != '0':
        raise RuntimeError('目标数据库已存在，必须查询原候选而非重复准备')
    with socket.socket() as probe:
        if probe.connect_ex(('127.0.0.1', port)) == 0:
            raise RuntimeError('回环端口已占用')
    candidate = staging / 'dimensions.jar'
    digest = hashlib.sha256(candidate.read_bytes()).hexdigest()
    if digest != identity['sha256']:
        raise RuntimeError('候选程序摘要不匹配')
    original = json.loads(run('docker', 'inspect', 'wx-editor-dimensions'))[0]
    config = Path(next(item['Source'] for item in original['Mounts'] if item['Destination'] == '/opt/wx/application.yaml'))
    before_hash = hashlib.sha256(config.read_bytes()).hexdigest()
    content = config.read_text()
    if content.count('/wx_editor?') != 1:
        raise RuntimeError('常驻数据源与演练来源不一致')
    # 仅复制结构，不复制账户、业务资源、场景或日志行。候选鉴权仍调用原真实权限服务。
    dump = subprocess.run(mysql_command('wx_editor', dump=True) + ['--no-data', '--skip-add-drop-table', '--skip-triggers'], capture_output=True, check=True).stdout
    sql(None, 'CREATE DATABASE `' + database + '` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;')
    sql(database, dump.decode())
    grants = sql(None, "SELECT DISTINCT GRANTEE FROM information_schema.schema_privileges WHERE table_schema='wx_editor' AND PRIVILEGE_TYPE='SELECT';").splitlines()
    if not grants:
        raise RuntimeError('未找到现有应用数据库用户授权，未启动候选服务')
    for grantee in grants:
        if not re.fullmatch(r"'[^'\\]+'@'[^'\\]+'", grantee):
            raise RuntimeError('数据库授权主体结构无效')
        sql(None, 'GRANT SELECT,INSERT,UPDATE,DELETE ON `' + database + '`.* TO ' + grantee + ';')
    sql(database, (staging / 'migration.sql').read_text())
    (staging / 'application.yaml').write_text(content.replace('/wx_editor?', '/' + database + '?'))
    # 不安装新依赖，复用常驻镜像和受限环境；凭据从私有环境文件注入，不进入 CLI 参数。
    environment = dict(entry.split('=', 1) for entry in original['Config']['Env'])
    with (staging / 'environment').open('w') as stream:
        for key, value in environment.items():
            if '\n' in value:
                raise RuntimeError('环境值不能包含换行')
            stream.write(key + '=' + value + '\n')
    container = 'wx-base-art01-candidate'
    if subprocess.run(['docker', 'inspect', container], capture_output=True).returncode == 0:
        raise RuntimeError('同名候选容器已存在，保留原状态等待查询')
    command = ['docker', 'run', '-d', '--name', container, '--network', 'host', '--memory', '1536m', '--entrypoint', 'java',
               '--env-file', str(staging / 'environment'), '-v', str(staging) + ':/opt/wx/base-art:ro']
    for item in original['Mounts']:
        if item['Destination'] not in ('/opt/wx/app.jar', '/opt/wx/extracted', '/opt/wx/application.yaml'):
            command += ['-v', item['Source'] + ':' + item['Destination'] + (':ro' if not item['RW'] else '')]
    command += [original['Config']['Image'], '-Xms128m', '-Xmx1024m', '-jar', '/opt/wx/base-art/dimensions.jar',
                '--spring.config.location=file:/opt/wx/base-art/application.yaml', '--server.address=127.0.0.1', '--server.port=' + str(port),
                '--spring.cloud.nacos.discovery.enabled=false', '--spring.cloud.nacos.config.enabled=false', '--xxl.job.enabled=false',
                '--dim3d.resource.batch-enabled=true']
    # 镜像账户需要读取配置和候选包；目录只读挂载，不向容器暴露可修改的常驻程序。
    uid = int(run('docker', 'exec', 'wx-editor-dimensions', 'id', '-u'))
    gid = int(run('docker', 'exec', 'wx-editor-dimensions', 'id', '-g'))
    for path in [staging, staging / 'application.yaml', candidate]:
        os.chown(path, uid, gid)
    os.chmod(staging, 0o750)
    run(*command)
    report = {'passed': False, 'container': container, 'database': database, 'port': port, 'jarSha256': digest,
              'businessConfigurationUnchanged': hashlib.sha256(config.read_bytes()).hexdigest() == before_hash,
              'businessDataCopied': False, 'registeredInDiscovery': False}
    for _ in range(60):
        if run('docker', 'inspect', '--format', '{{.State.Running}}', container) != 'true':
            break
        try:
            with urllib.request.urlopen('http://127.0.0.1:' + str(port) + '/actuator/health', timeout=2) as response:
                if json.load(response).get('status') == 'UP':
                    report['passed'] = True
                    break
        except Exception:
            pass
        time.sleep(2)
    (staging / 'prepared.json').write_text(json.dumps(report, indent=2))
    print(json.dumps(report))
    if not report['passed']:
        raise RuntimeError('候选服务未健康；保留原容器与数据库用于诊断，常驻服务未改变')


if __name__ == '__main__':
    main()
