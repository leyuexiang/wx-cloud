import hashlib
import json
import re
import ssl
import sys
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import parse_qs, urlsplit, urlunsplit

root = Path('/home/wx-scene04-image-20261203')
port = int(sys.argv[1])
assert port in (48112, 48102)
ticket = sys.stdin.read().strip()
assert re.fullmatch(r'[A-Za-z0-9_-]{40,256}', ticket)
expected_pub = 'PUB-2128397449007525889'
expected_image = 'b86f557c8bcf89cbb4d33aaa0fa809be928c7cebba8f5ee402cad501deafc659'
endpoint = f'http://127.0.0.1:{port}/admin-api/dim3d/scene/publication/preview/'
cert = '/home/wx-editor-web148/releases/iot-web-20261111/server.crt'
context = ssl.create_default_context()
context.load_verify_locations(cafile=cert)


def api(part, payload=None):
    headers = {'X-Scene-Ticket': ticket}
    data = b''
    if payload is not None:
        headers['Content-Type'] = 'application/json'
        data = json.dumps(payload).encode()
    req = urllib.request.Request(endpoint + part, method='POST', data=data, headers=headers)
    with urllib.request.urlopen(req, timeout=15) as res:
        body = json.load(res)
    if body.get('code') != 200:
        raise RuntimeError(f"{part}: business code {body.get('code')}")
    return body['data']


def signed_url(url, prefix):
    uri = urlsplit(url)
    assert uri.scheme == 'https' and uri.netloc == '192.168.10.148:9444' and uri.path.startswith(prefix)
    parameters = parse_qs(uri.query)
    assert re.fullmatch('[a-f0-9]{64}', parameters['X-Amz-Signature'][0])
    assert 0 < int(parameters['X-Amz-Expires'][0]) <= 300
    return uri


def download(url, amount=0):
    req = urllib.request.Request(url, headers={'Range': f'bytes=0-{amount - 1}'} if amount else {})
    with urllib.request.urlopen(req, timeout=18, context=context) as response:
        assert response.status == (206 if amount else 200)
        return response.read(amount if amount else 30_000_001)


for part in ('sceneBasic', 'threeD', 'twoD'):
    assert api(part)['publicationId'] == expected_pub
batch = api('dependenciesByinstances', ['106214265351471104', '106650552627945472'])
assert batch['publicationId'] == expected_pub and len(batch['items']) == 2
image = next(x for x in batch['resourceMetas'] if x['kind'] == 'image' and x['assetId'] == '44')
model = next(x for x in batch['resourceMetas'] if x['kind'] == 'unity-model' and x['assetId'] == '2128373147629580290')
uri = signed_url(image['url'], '/wx-art-test148/images/')
image_bytes = download(image['url'])
assert len(image_bytes) == 26056 and hashlib.sha256(image_bytes).hexdigest() == expected_image
try:
    download(urlunsplit(uri._replace(query='')))
except urllib.error.HTTPError as error:
    assert error.code in (401, 403)
else:
    raise RuntimeError('unsigned image unexpectedly readable')
manifest_url = api('file', {'resourceKey': model['resourceKey'], 'path': model['manifestPath']})['fileUrl']
signed_url(manifest_url, '/wx-art-test148/resources/')
manifest_bytes = download(manifest_url)
assert hashlib.sha256(manifest_bytes).hexdigest() == model['manifestSha256'].removeprefix('sha256:')
manifest = json.loads(manifest_bytes)
model_url = api('file', {'resourceKey': model['resourceKey'], 'path': manifest['entry']['modelPath']})['fileUrl']
signed_url(model_url, '/wx-art-test148/resources/')
assert download(model_url, 4) == b'glTF'
print(f'PORT={port}; INITIAL=3; BATCH=2; IMAGE_BYTES={len(image_bytes)}; UNSIGNED=DENIED; MODEL=GLB')
if port == 48112:
    (root / 'candidate-real-asset.ok').touch()
