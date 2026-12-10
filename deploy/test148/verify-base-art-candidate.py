"""真实账号、回环 HTTP 与 HTTPS 对象存储验证；只写本轮空候选库，报告不含凭据和签名。"""
from pathlib import Path
import base64
import hashlib
import json
import os
import re
import ssl
import urllib.error
import urllib.parse
import urllib.request
import uuid
from server_support import mysql_command

ROOT = Path('/opt/wx/editor-test148')
STAGE = ROOT / 'base-art01-candidate'


def canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()


def api(port, path, identity=None, method='GET', body=None):
    headers = {'Content-Type': 'application/json'}
    if identity:
        headers.update({'tenant-id': str(identity['tenantId']), 'Authorization': 'Bearer ' + identity.get('token', '')})
    request = urllib.request.Request('http://127.0.0.1:' + str(port) + path, headers=headers, method=method,
                                     data=canonical(body) if body is not None else None)
    try:
        response = urllib.request.urlopen(request, timeout=45)
    except urllib.error.HTTPError as error:
        response = error
    return json.load(response)


def main(shared=False):
    global STAGE
    os.umask(0o077)
    if shared:
        deployed=json.loads((ROOT/'base-art01-rollout-20261209/deployment.json').read_text())
        if deployed.get('status')!='DEPLOYED':
            raise RuntimeError('现有入口尚未完成授权切换，禁止写入验收资源')
        STAGE=ROOT/'base-art01-rollout-20261209/verification'
        STAGE.mkdir(exist_ok=True,mode=0o700)
        config={'database':'wx_editor','port':12522}
    else:
        config = json.loads((STAGE / 'input.json').read_text())
    port=config['port']
    if not shared and (not re.fullmatch(r'wx_base_art01_test_[0-9a-f]{12}', config['database']) or port != 48294):
        raise RuntimeError('候选环境身份无效')
    source = (ROOT/'base-art01-candidate' if shared else STAGE) / 'unity-artifact-final'
    artifact = json.loads((source / 'artifact-set.json').read_bytes())
    checks, identities = [], []
    report = {'passed': False, 'database': config['database'], 'checks': checks, 'physicalObjectsDeleted': False,
              'businessServiceReplaced': shared, 'throughExistingGateway': shared, 'secretsRecorded': False}
    def check(name, success):
        checks.append({'name': name, 'passed': bool(success)})
        if not success:
            raise RuntimeError(name)
    def data(response, label):
        check(label, response.get('code') == 200)
        return response['data']
    def call(path, body=None, method=None, identity=None):
        return api(port, '/admin-api/dim3d/' + path, identity or actor, method or ('POST' if body is not None else 'GET'), body)
    try:
        available = json.loads((ROOT / 'test-identities.json').read_text())
        actor = next(dict(row) for row in available if row['tenantId'] == 2 and row['username'] == 'tenantadmin')
        viewer = next(dict(row) for row in available if row['tenantId'] == 2 and row['username'] != 'tenantadmin')
        for identity in (actor, viewer):
            login = data(api(12522, '/admin-api/system/auth/login', identity, 'POST',
                             {'username': identity['username'], 'password': identity['password']}), '真实账号登录:' + str(identity['id']))
            identity['token'] = login['accessToken']
            identities.append(identity)
        dictionary = data(api(12522, '/admin-api/system/dict/data/type/dim3d_model_category', actor), '读取真实分类字典')
        category = next(row['dictValue'] for row in dictionary if row.get('status', 0) in (0, '0'))
        check('批量管理匿名拒绝', api(port, '/admin-api/dim3d/resource-batches/capabilities').get('code') != 200)
        capabilities = data(call('resource-batches/capabilities'), '候选批量能力可读')
        check('能力开关启用且格式明确', capabilities['enabled'] and 'unity.assetbundle-set.v1' in capabilities['contentFormats'])
        plan = {'schemaVersion': 'wx.art-publish-plan.v1', 'operationId': str(uuid.uuid4()), 'resourceScope': 'TENANT_SHARED',
                'sourceNamespace': artifact['sourceNamespace'], 'artifactHash': artifact['contentHash'], 'groups': []}
        grouped = {}
        for entry in artifact['entries']:
            grouped.setdefault(entry['packId'], []).append({'action': 'CREATE', 'sourceKey': entry['sourceKey'],
                'metadata': {'resourceName': 'BAR 真实基础模型 ' + str(len(grouped)) + ' ' + entry['sourceKey'].split('/')[-1], 'category': category}})
        plan['groups'] = sorted([{'groupId': str(uuid.uuid4()), 'bindings': sorted(rows, key=lambda row: row['sourceKey'])}
                                 for rows in grouped.values()], key=lambda group: group['groupId'])
        def sign(value):
            value.pop('planHash', None)
            value['planHash'] = hashlib.sha256(canonical(value)).hexdigest()
        sign(plan)
        metadata = [{'path': artifact[key], 'base64': base64.b64encode((source / artifact[key]).read_bytes()).decode()}
                    for key in ('releaseManifestPath', 'catalogPath', 'packManifestPath')]
        request = {'plan': plan, 'artifactSet': artifact, 'metadata': metadata}
        request_file = STAGE / 'publish-request.json'
        # 在网络请求前固定同一计划，失败重跑继续原批次，不抢占已预留的来源或重新分配 ID。
        if request_file.exists():
            request = json.loads(request_file.read_bytes())
            plan = request['plan']
        else:
            request_file.write_bytes(canonical(request))
        prepared = data(call('resource-batches', request), '准备真实发布批次')
        operation = 'resource-batches/' + plan['operationId']
        report['operationId'] = plan['operationId']
        report['artifactHash'] = artifact['contentHash']
        def assigned(receipt):
            return {row['sourceKey']: row['resourceId'] for group in receipt['groups'] for row in group['bindings']}
        ids = assigned(prepared['receipt'])
        report['resourceIds'] = ids
        check('三个模型各有独立字符串 ID', len(ids) == 3 and len(set(ids.values())) == 3 and all(isinstance(value, str) for value in ids.values()))
        check('同包及共享依赖最多四个网络文件，恢复复用已冻结内容', 0 <= len(prepared['missingFiles']) <= 4)
        report['missingFileCount'] = len(prepared['missingFiles'])
        check('准备重放不重新分配 ID', assigned(data(call('resource-batches', request), '重放原准备')['receipt']) == ids)
        check('普通用户不能准备批次', call('resource-batches', request, identity=viewer).get('code') != 200)
        # 从已配置入口的证书文件建立信任，完整校验有效期和主机名，不使用跳过证书检查。
        nginx = Path('/www/server/panel/vhost/nginx/jtyf-resource-upload.conf').read_text()
        certificate = re.search(r'(?m)^\s*ssl_certificate\s+([^;]+);', nginx).group(1)
        context = ssl.create_default_context(cafile=certificate)
        targets = data(call(operation + '/upload-targets', {'paths': prepared['missingFiles']}), '签发唯一上传目标')['targets']
        for target in targets:
            parsed = urllib.parse.urlsplit(target['url'])
            check('上传只到既有 HTTPS 暂存入口', parsed.scheme == 'https' and parsed.netloc == '192.168.10.148:9445'
                  and '/resources/staging/art-batches/' in parsed.path)
            content = (source / target['path']).read_bytes()
            with urllib.request.urlopen(urllib.request.Request(target['url'], data=content, method='PUT',
                                        headers={'Content-Type': 'application/octet-stream'}), context=context, timeout=45) as response:
                check('真实物理文件 PUT:' + target['path'], response.status == 200)
        receipt = None
        for group in plan['groups']:
            receipt = data(call(operation + '/groups/' + group['groupId'] + '/commit', {'planHash': plan['planHash']}), '提交独立发布组')
        check('全部发布组已提交', receipt['status'] == 'COMMITTED' and assigned(receipt) == ids)
        check('回执丢失后查询原操作一致', data(call(operation), '查询原操作') == receipt)
        check('重复提交不增加修订', data(call(operation + '/groups/' + plan['groups'][0]['groupId'] + '/commit',
              {'planHash': plan['planHash']}), '重放原提交') == receipt)
        report['receipt'] = receipt
        for key, resource in ids.items():
            check('旧消费者未协商不能误读 v2', call('resources/' + resource + '/current').get('code') != 200)
            descriptor = data(call('resources/' + resource + '/current?acceptedFormats=unity.assetbundle-set.v1'), '读取独立资源描述')
            with urllib.request.urlopen(descriptor['manifestUrl'], context=context, timeout=30) as response:
                manifest_bytes = response.read()
            check('独立清单字节摘要正确', hashlib.sha256(manifest_bytes).hexdigest() == descriptor['manifestSha256'])
            manifest = json.loads(manifest_bytes)
            check('入口精确绑定来源和资源 ID', manifest['entry']['sourceKey'] == key and manifest['resourceId'] == resource)
            for file in manifest['files']:
                query = urllib.parse.urlencode({'revision': descriptor['currentRevision'], 'contentHash': descriptor['contentHash'], 'path': file['path']})
                signed = data(call('resources/' + resource + '/file?' + query), '签发闭包成员下载')
                with urllib.request.urlopen(signed['fileUrl'], context=context, timeout=30) as response:
                    content = response.read()
                check('共享对象实际下载摘要匹配', len(content) == int(file['size']) and hashlib.sha256(content).hexdigest() == file['sha256'])
            query = urllib.parse.urlencode({'revision': '1', 'contentHash': descriptor['contentHash'], 'path': 'not-in-closure'})
            check('闭包外文件不能签发', call('resources/' + resource + '/file?' + query).get('code') != 200)
        mappings = data(call('resource-batches/sources?' + urllib.parse.urlencode({'resourceScope': 'TENANT_SHARED',
                        'sourceNamespace': artifact['sourceNamespace']})), '读取来源到稳定 ID 映射')['sources']
        check('来源映射与发布 ID 一致', {row['sourceKey']: row['resourceId'] for row in mappings} == ids)
        other_file = ROOT / 'art02-identities.json'
        other = dict(json.loads(other_file.read_text())[0])
        login = data(api(12522, '/admin-api/system/auth/login', other, 'POST',
                         {'username': other['username'], 'password': other['password']}), '另一租户真实账号登录')
        other['token'] = login['accessToken']
        identities.append(other)
        resource = next(iter(ids.values()))
        check('另一真实租户不能读取当前资源', call('resources/' + resource + '/current?acceptedFormats=unity.assetbundle-set.v1', identity=other).get('code') != 200)
        check('另一真实租户不能查询发布批次', call(operation, identity=other).get('code') != 200)
        def source_rows():
            return data(call('resource-batches/sources?' + urllib.parse.urlencode({'resourceScope': 'TENANT_SHARED',
                'sourceNamespace': artifact['sourceNamespace']})), '读取目录并发快照')['sources']
        def rename_request(name):
            current = source_rows()
            selected = current[0]
            # 同旧包影响全部显式确认，未修改的模型继续保持其独立旧修订。
            rows = []
            for row in current:
                if row['packId'] != selected['packId']:
                    continue
                binding = {'sourceKey': row['sourceKey'], 'resourceId': row['resourceId'], 'expectedRevision': row['revision'],
                           'expectedMetadataHash': row['metadataHash'], 'action': 'KEEP'}
                if row['sourceKey'] == selected['sourceKey']:
                    binding.update(action='REPLACE', metadata={'resourceName': name, 'category': row['category']})
                rows.append(binding)
            change = {'schemaVersion': plan['schemaVersion'], 'operationId': str(uuid.uuid4()), 'resourceScope': plan['resourceScope'],
                      'sourceNamespace': plan['sourceNamespace'], 'artifactHash': plan['artifactHash'],
                      'groups': [{'groupId': str(uuid.uuid4()), 'bindings': sorted(rows, key=lambda row: row['sourceKey'])}]}
            sign(change)
            return {'plan': change, 'artifactSet': artifact, 'metadata': metadata}, selected['resourceId']
        stale, changed_id = rename_request('BAR 未提交目录名称')
        winner, _ = rename_request('BAR 已确认目录名称 ' + uuid.uuid4().hex[:8])
        stale_ready = data(call('resource-batches', stale), '准备目录并发请求 A')
        winner_ready = data(call('resource-batches', winner), '准备目录并发请求 B')
        check('改名分类不重新上传物理包', not stale_ready['missingFiles'] and not winner_ready['missingFiles'])
        def commit_request(value):
            p = value['plan']
            return data(call('resource-batches/' + p['operationId'] + '/groups/' + p['groups'][0]['groupId'] + '/commit',
                        {'planHash': p['planHash']}), '提交目录或保留组')
        check('目录更新原子成功', commit_request(winner)['status'] == 'COMMITTED')
        rejected = commit_request(stale)
        check('目录并发冲突整组拒绝', rejected['status'] == 'FAILED' and rejected['groups'][0]['status'] == 'CONFLICT')
        renamed = data(call('resources/' + changed_id + '/current?acceptedFormats=unity.assetbundle-set.v1'), '读取改名后当前描述')
        check('改名保留 ID 和内容修订', renamed['resourceId'] == changed_id and renamed['currentRevision'] == '1' and renamed['resourceName'].startswith('BAR 已确认目录名称'))
        cancelled, _ = rename_request('BAR 已取消目录更新')
        data(call('resource-batches', cancelled), '准备待取消组')
        cancel_path = 'resource-batches/' + cancelled['plan']['operationId']
        check('服务端取消未提交组', data(call(cancel_path + '/cancel', {}), '取消原批次')['status'] == 'CANCELLED')
        check('取消结果可按原操作恢复查询', data(call(cancel_path), '查询取消批次')['status'] == 'CANCELLED')
        unchanged = data(call('resources/' + changed_id + '/current?acceptedFormats=unity.assetbundle-set.v1'), '读取取消后当前描述')
        check('取消不改写已发布内容和目录', unchanged['resourceName'] == renamed['resourceName'] and unchanged['currentRevision'] == '1')
        # 共享入口仅核对本轮来源对应目录，不能把旧目录算成验收失败或清理对象。
        resource_ids=','.join(ids.values())
        if not re.fullmatch(r'[0-9,]+',resource_ids):
            raise RuntimeError('回执资源 ID 格式无效')
        query = 'SELECT COUNT(*) FROM wx_3d_art_object; SELECT COUNT(*) FROM wx_3d_art_binding; SELECT COUNT(*) FROM wx_3d_model'
        query += (' WHERE resource_id IN ('+resource_ids+')' if shared else '')+';'
        counts = subprocess_output(config['database'], query)
        check('六份共享对象、三绑定和三目录原子落库', counts == ['6', '3', '3'])
        report['passed'] = True
    except Exception as error:
        report['failureType'] = type(error).__name__
        report['lastCheck'] = checks[-1] if checks else None
        raise
    finally:
        for identity in identities:
            try:
                api(12522, '/admin-api/system/auth/logout', identity, 'POST')
            except Exception:
                pass
            identity.pop('token', None)
        (STAGE / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2))
        print(json.dumps({'passed': report['passed'], 'checks': len(checks), 'database': config['database'], 'lastCheck': report.get('lastCheck')}, ensure_ascii=False))


def subprocess_output(database, query):
    import subprocess
    return subprocess.check_output(mysql_command(database) + ['-N', '-B'], input=query.encode()).decode().splitlines()


if __name__ == '__main__':
    import argparse
    parser=argparse.ArgumentParser()
    parser.add_argument('--shared-authorized',action='store_true',help='仅在授权切换成功后验证既有网关入口')
    main(parser.parse_args().shared_authorized)
