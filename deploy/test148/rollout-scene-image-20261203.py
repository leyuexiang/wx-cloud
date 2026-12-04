import hashlib
import http.client
import json
import os
import shutil
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path('/home/wx-scene04-image-20261203')
BACKUP = ROOT / 'backup'
CURRENT = 'wx-editor-dimensions-scene04'
CANDIDATE = 'wx-editor-dimensions-scene04-image-candidate'
OLD = 'wx-editor-dimensions-scene04-image-before'
NGINX = '/www/server/nginx/sbin/nginx'
SITE = Path('/www/server/panel/vhost/nginx/jtyf-resource-download.conf')
JAR = ROOT / 'source/wx-module-3d/target/wx-module-3d.jar'
CANDIDATE_PORT = 48112
LIVE_PORT = 48102


def run(*args):
    return subprocess.check_output(args, stderr=subprocess.PIPE).decode().strip()


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def inspect(name):
    return json.loads(run('docker', 'inspect', name))[0]


def create(name, port, original):
    # 从本批现行容器复用运行用户、资源限制、只读挂载和配置。仅替换程序、端口和签发配对。
    class Docker(http.client.HTTPConnection):
        def connect(self):
            self.sock = socket.socket(socket.AF_UNIX)
            self.sock.connect('/var/run/docker.sock')
    config = original['Config'].copy()
    host = original['HostConfig'].copy()
    mounts = host['Binds']
    assert sum(':/opt/wx/app.jar:' in value for value in mounts) == 1
    host['Binds'] = [str(JAR) + ':/opt/wx/app.jar:ro' if ':/opt/wx/app.jar:' in value else value for value in mounts]
    assert host['NetworkMode'] == 'host'
    if port != LIVE_PORT:
        host['RestartPolicy'] = {'Name': 'no', 'MaximumRetryCount': 0}
    args = config['Cmd']
    assert args.count('--server.port=48102') == 1 and '--server.address=127.0.0.1' in args
    config['Cmd'] = [f'--server.port={port}' if arg == '--server.port=48102' else arg for arg in args] + [
        '--dim3d.scene-image-download.storage-endpoint=http://192.168.10.148:9000',
        '--dim3d.scene-image-download.storage-bucket=wx-art-test148',
        '--dim3d.scene-image-download.public-endpoint=https://192.168.10.148:9444',
    ]
    config['Image'] = original['Image']
    config['HostConfig'] = host
    conn = Docker('localhost', timeout=15)
    conn.request('POST', '/containers/create?name=' + name, json.dumps(config), {'Content-Type': 'application/json'})
    response = conn.getresponse()
    payload = response.read()
    conn.close()
    if response.status != 201:
        raise RuntimeError('创建候选容器失败，状态码 ' + str(response.status))
    return json.loads(payload)['Id']


def request(url, body=None):
    req = urllib.request.Request(url, data=body, headers={'Content-Type': 'application/json'} if body else {})
    with urllib.request.urlopen(req, timeout=4) as res:
        return json.load(res)


def ready(port):
    origin = f'http://127.0.0.1:{port}'
    for _ in range(60):
        try:
            if request(origin + '/actuator/health')['status'] == 'UP':
                for part in ('sceneBasic', 'threeD', 'twoD', 'dependenciesByinstances'):
                    if request(origin + '/admin-api/dim3d/scene/publication/preview/' + part, b'[]')['code'] != 401:
                        raise RuntimeError('无票据请求未按预期拒绝')
                return
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            time.sleep(1)
    raise RuntimeError('候选服务健康检查超时')


def stage():
    assert (ROOT / 'build-passed').is_file()
    assert digest(JAR) == (ROOT / 'candidate-sha256.txt').read_text().split()[0]
    BACKUP.mkdir(mode=0o700, exist_ok=True)
    original = inspect(CURRENT)
    assert original['State']['Running']
    assert not (BACKUP / 'container.json').exists()
    (BACKUP / 'container.json').write_text(json.dumps(original))  # 仅在权限受限备份目录保存运行参数。
    for dest, name in [('/opt/wx/app.jar', 'dimensions.jar'), ('/opt/wx/application.yaml', 'dimensions.yaml')]:
        path = next(Path(value['Source']) for value in original['Mounts'] if value['Destination'] == dest)
        shutil.copy2(path, BACKUP / name)
    shutil.copy2(SITE, BACKUP / 'download.conf')
    backups = {path.name: digest(path) for path in BACKUP.iterdir()}
    (ROOT / 'backup-sha256.json').write_text(json.dumps(backups))
    old_line = 'location /wx-art-test148/resources/ {'
    text = SITE.read_text()
    assert text.count(old_line) == 1 and 'proxy_set_header Host $http_host;' in text
    (ROOT / 'download.next.conf').write_text(text.replace(old_line, 'location ~ ^/wx-art-test148/(resources|images)/ {', 1))
    create(CANDIDATE, CANDIDATE_PORT, original)
    run('docker', 'start', CANDIDATE)
    ready(CANDIDATE_PORT)
    print('CANDIDATE_READY=48112; ANONYMOUS_BLOCKED=4; BACKUP=OK')


def write_site(source):
    # 写入之前校对实况摘要，写入后检查完整代理配置。校验失败由调用方恢复备份。
    temp = SITE.with_name('.scene-img-download-next')
    shutil.copy2(source, temp)
    shutil.copymode(SITE, temp)
    os.replace(temp, SITE)
    run(NGINX, '-t')
    run(NGINX, '-s', 'reload')


def proxy():
    assert digest(SITE) == digest(BACKUP / 'download.conf')
    try:
        write_site(ROOT / 'download.next.conf')
    except BaseException:
        write_site(BACKUP / 'download.conf')
        raise
    print('PROXY_CONFIG_OK=' + digest(SITE))


def publish():
    original = json.loads((BACKUP / 'container.json').read_text())
    assert inspect(CURRENT)['Id'] == original['Id'] and inspect(CANDIDATE)['State']['Running']
    assert digest(SITE) == digest(ROOT / 'download.next.conf') and (ROOT / 'candidate-real-asset.ok').is_file()
    run('docker', 'rename', CURRENT, OLD)
    try:
        create(CURRENT, LIVE_PORT, original)
        run('docker', 'stop', '-t', '15', OLD)
        run('docker', 'start', CURRENT)
        ready(LIVE_PORT)
    except BaseException:
        rollback_backend()
        raise
    after = inspect(CURRENT)
    assert digest(Path(next(item['Source'] for item in after['Mounts'] if item['Destination'] == '/opt/wx/app.jar'))) == digest(JAR)
    print('LIVE_READY=48102; PACKAGE_SHA256=' + digest(JAR))


def rollback_backend():
    # 原始容器保留原挂载和参数，回退无需重新构建或处理数据库。
    try:
        inspect(CURRENT)
    except subprocess.CalledProcessError:
        pass
    else:
        run('docker', 'rm', '-f', CURRENT)
    run('docker', 'rename', OLD, CURRENT)
    run('docker', 'start', CURRENT)
    ready(LIVE_PORT)


def rollback_proxy():
    assert digest(SITE) == digest(ROOT / 'download.next.conf')
    write_site(BACKUP / 'download.conf')
    print('PROXY_RESTORED=OK')


os.umask(0o077)
{'stage': stage, 'proxy': proxy, 'publish': publish,
 'rollback-backend': rollback_backend, 'rollback-proxy': rollback_proxy}[sys.argv[1]]()
