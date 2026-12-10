"""基础美术共享对象只读保留审计：保护全部历史绑定和未完成操作，绝不删除对象或修改业务表。"""
from pathlib import Path
import argparse
from collections import defaultdict
import hashlib
import importlib.util
import json
import os
import re
import subprocess
import time
from server_support import mysql_command

ROOT = Path('/opt/wx/editor-test148')


def classify(objects, bindings, pending):
    """对象摘要只在同一可信域比较；一个模型退出不会成为删除共享依赖的依据。"""
    reasons = defaultdict(set)
    for domain, resource, revision, files in bindings:
        for file in files:
            reasons[(domain, file['sha256'], str(file['size']))].add('历史绑定:' + resource + '/' + revision)
    for domain, operation, files in pending:
        for file in files:
            reasons[(domain, file['sha256'], str(file['size']))].add('未完成操作:' + operation)
    result = []
    for row in objects:
        key = (row['domain'], row['sha256'], str(row['size']))
        why = sorted(reasons[key])
        result.append({**row, 'action': 'RETAIN' if why else 'REVIEW_ONLY', 'reasons': why or ['当前未发现引用；需核对并发快照、外部保留和物理对象后另行授权']})
    return result


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--database', required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--shared', action='store_true', help='只读审计已完成本次切换的共享库')
    args = parser.parse_args()
    shared=args.shared and args.database=='wx_editor'
    if shared:
        deployment=json.loads((ROOT/'base-art01-rollout-20261209/deployment.json').read_text())
        if deployment.get('status')!='DEPLOYED':
            raise RuntimeError('共享库尚无本次切换回执')
    if not shared and not re.fullmatch(r'wx_base_art01_test_[0-9a-f]{12}', args.database):
        raise RuntimeError('当前入口仅开放明确的独立基础美术演练库')
    output = args.output.resolve()
    report_root=ROOT/('base-art01-rollout-20261209' if shared else 'base-art01-candidate')
    if not output.is_relative_to(report_root) or output.exists():
        raise RuntimeError('报告须为本轮目录下全新路径')
    def query(sql):
        raw = subprocess.check_output(mysql_command(args.database) + ['-N', '-B', '-r'], input=sql.encode()).decode()
        return [json.loads(line) for line in raw.splitlines()]
    # 单次只读一致性事务获得全部关系事实；对象本身不可变，事务外读取不会占用发布写锁。
    statements = [
        "SELECT JSON_OBJECT('kind','object','domain',domain_id,'sha256',sha256,'size',CAST(object_size AS CHAR),'prefix',storage_prefix,'path',relative_path) FROM wx_3d_art_object ORDER BY domain_id,sha256,object_size;",
        "SELECT JSON_OBJECT('kind','binding','domain',domain_id,'resource',CAST(resource_id AS CHAR),'revision',CAST(revision AS CHAR),'prefix',manifest_prefix,'path',manifest_path,'sha256',manifest_sha256) FROM wx_3d_art_binding ORDER BY resource_id,revision;",
        "SELECT JSON_OBJECT('kind','operation','domain',domain_id,'operation',id,'files',file_plan_json) FROM wx_3d_art_operation WHERE status IN ('PREPARED','RUNNING','PARTIAL','FAILED') OR EXISTS(SELECT 1 FROM wx_3d_art_group g WHERE g.operation_id=wx_3d_art_operation.id AND g.status='VERIFYING');",
    ]
    rows = query('SET TRANSACTION ISOLATION LEVEL REPEATABLE READ; START TRANSACTION READ ONLY;\n' + '\n'.join(statements) + '\nCOMMIT;')
    objects = [{k: row[k] for k in ('domain', 'sha256', 'size', 'prefix', 'path')} for row in rows if row['kind'] == 'object']
    spec = importlib.util.spec_from_file_location('art_audit_s3', ROOT / 'art-s3-test-support.py')
    s3 = importlib.util.module_from_spec(spec); spec.loader.exec_module(s3)
    bindings = []
    for row in rows:
        if row['kind'] != 'binding':
            continue
        prefix = row['prefix']
        if not prefix.startswith('resources/artifacts/' + row['domain'] + '/') or not re.fullmatch(r'[A-Za-z0-9_./-]+', prefix + row['path']):
            raise RuntimeError('绑定对象路径与可信域不一致')
        status, content = s3.request('GET', '/wx-art-test148/' + prefix + row['path'])
        if status != 200 or hashlib.sha256(content).hexdigest() != row['sha256']:
            raise RuntimeError('历史绑定清单缺失或摘要不一致，审计不生成清理意见')
        manifest = json.loads(content)
        if manifest['resourceId'] != row['resource']:
            raise RuntimeError('历史绑定身份不一致')
        bindings.append((row['domain'], row['resource'], row['revision'], manifest['files']))
    pending = [(row['domain'], row['operation'], json.loads(row['files'])) for row in rows if row['kind'] == 'operation']
    result = classify(objects, bindings, pending)
    report = {'passed': True, 'database': args.database, 'readOnly': True, 'physicalEnumeration': False,
              'physicalDeletionPerformed': False, 'capturedEpochSeconds': int(time.time()), 'historicalBindings': len(bindings),
              'pendingOperations': len(pending), 'objects': result, 'retained': sum(row['action'] == 'RETAIN' for row in result),
              'reviewOnly': sum(row['action'] == 'REVIEW_ONLY' for row in result)}
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2))
    print(json.dumps({k: v for k, v in report.items() if k != 'objects'}, ensure_ascii=False))


if __name__ == '__main__':
    main()
