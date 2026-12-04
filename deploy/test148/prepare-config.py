"""从项目现有配置生成测试服务器的独立配置，不在文件中写入真实密钥。"""

from pathlib import Path
import copy
import os
import yaml

from openapi_support import enable_openapi


def merge(target, incoming):
    """合并现有多文档配置，保留同一顶级键下的各项设置。"""
    for key, value in incoming.items():
        if isinstance(value, dict) and isinstance(target.get(key), dict):
            merge(target[key], value)
        else:
            target[key] = copy.deepcopy(value)
    return target


class ExistingConfigLoader(yaml.SafeLoader):
    """兼容历史配置中重复出现的顶级配置段，生成结果使用唯一键。"""


def construct_mapping(loader, node):
    result = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=True)
        value = loader.construct_object(value_node, deep=True)
        if key in result and isinstance(result[key], dict) and isinstance(value, dict):
            merge(result[key], value)
        else:
            result[key] = value
    return result


ExistingConfigLoader.add_constructor(
    yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG, construct_mapping
)


def replace_placeholders(value):
    """未接入的外部集成使用测试环境变量占位，不能沿用旧明文配置。"""
    if isinstance(value, str):
        return value.replace("${REDACTED_SECRET}", "${WX_RUNTIME_SECRET}")
    if isinstance(value, dict):
        return {key: replace_placeholders(item) for key, item in value.items()}
    if isinstance(value, list):
        return [replace_placeholders(item) for item in value]
    return value


ROOT = Path(__file__).resolve().parents[2]
# 可将生成结果写入独立发布目录，避免现场部署覆盖仓库内的配置基线。
OUT = Path(os.environ.get("WX_CONFIG_OUTPUT", Path(__file__).resolve().parent / "config"))
OUT.mkdir(parents=True, exist_ok=True)
MODULES = {
    "dimensions": ("wx-module-3d", int(os.environ.get("WX_DIMENSIONS_PORT", "48192"))),
    "system": ("wx-module-system/wx-module-system-biz", int(os.environ.get("WX_SYSTEM_PORT", "48181"))),
    "infra": ("wx-module-infra/wx-module-infra-biz", int(os.environ.get("WX_INFRA_PORT", "48182"))),
    "gateway": ("wx-gateway", 12532),
}

for service, (module, port) in MODULES.items():
    config = {}
    source = ROOT / module / "src/main/resources/application.yaml"
    for document in yaml.load_all(source.read_text(encoding="utf-8-sig"), ExistingConfigLoader):
        merge(config, document or {})
    config = replace_placeholders(config)
    config.pop("rocketmq", None)
    config.setdefault("spring", {}).pop("config", None)
    config["spring"].pop("profiles", None)
    config["spring"]["cloud"] = {
        "nacos": {
            "discovery": {"enabled": False},
            "config": {"enabled": False, "import-check": {"enabled": False}},
        },
        "discovery": {"client": {"simple": {"instances": {
            # 注册中心关闭时，服务调用和网关必须使用同一组实际部署端口。
            "system-server": [{"uri": f"http://127.0.0.1:{MODULES['system'][1]}"}],
            "infra-server": [{"uri": f"http://127.0.0.1:{MODULES['infra'][1]}"}],
            "dimensions-server": [{"uri": f"http://127.0.0.1:{MODULES['dimensions'][1]}"}],
        }}}},
    }
    config["server"] = {
        "port": "${WX_GATEWAY_PORT:12532}" if service == "gateway" else port,
        "address": "0.0.0.0" if service == "gateway" else "127.0.0.1",
    }
    config["management"] = {"endpoints": {"web": {"exposure": {"include": "health,info"}}},
                            "endpoint": {"health": {"show-details": "never"}}}
    config["logging"] = {"file": {"name": f"/app/logs/wx-{service}.log"},
                         "level": {"root": "INFO"}}
    config["wx"] = config.get("wx", {})
    config["wx"].pop("env", None)
    if service == "gateway":
        # 当前前端字典跳过平台段；仅改写这个只读入口，复用系统服务登录与租户校验。
        routes = [{
            "id": "system-dictionary-test148",
            "uri": f"http://127.0.0.1:{MODULES['system'][1]}",
            "predicates": ["Path=/api/system/dict/data/type/{dictType}"],
            "filters": ["RemoveRequestHeader=x-bot-user",
                        # 保留替换组转义，避免配置绑定阶段误读成环境变量。
                        r"RewritePath=/api/system/dict/data/type/(?<dictType>[^/]+), /admin-api/system/dict/data/type/$\{dictType}"],
        }, {
            "id": "image-oss-upload-test148",
            "uri": f"http://127.0.0.1:{MODULES['infra'][1]}",
            "predicates": ["Path=/api/resource/oss/upload"],
            "filters": ["RemoveRequestHeader=x-bot-user",
                        "RewritePath=/api/resource/oss/upload, /admin-api/infra/file/resource/oss/upload"],
        }, {
            # 实际运行的 wx-vue-unity 使用 admin 模式，保留与公共 /api 相同的受控上传入口。
            "id": "admin-image-oss-upload-test148",
            "uri": f"http://127.0.0.1:{MODULES['infra'][1]}",
            "predicates": ["Path=/admin-api/resource/oss/upload"],
            "filters": ["RemoveRequestHeader=x-bot-user",
                        "RewritePath=/admin-api/resource/oss/upload, /admin-api/infra/file/resource/oss/upload"],
        }, {
            "id": "admin-image-oss-list-by-id-test148",
            "uri": f"http://127.0.0.1:{MODULES['infra'][1]}",
            "predicates": ["Path=/admin-api/resource/oss/listByIds/{ids}"],
            "filters": ["RemoveRequestHeader=x-bot-user",
                        r"RewritePath=/admin-api/resource/oss/listByIds/(?<ids>[^/]+), /admin-api/infra/file/resource/oss/listByIds/$\{ids}"],
        }, {
            "id": "image-oss-list-by-id-test148",
            "uri": f"http://127.0.0.1:{MODULES['infra'][1]}",
            "predicates": ["Path=/api/resource/oss/listByIds/{ids}"],
            "filters": ["RemoveRequestHeader=x-bot-user",
                        r"RewritePath=/api/resource/oss/listByIds/(?<ids>[^/]+), /admin-api/infra/file/resource/oss/listByIds/$\{ids}"],
        }]
        for name in ("system", "infra", "dimensions"):
            upstream = MODULES[name][1]
            predicates = f"Path=/admin-api/{name}/**,/app-api/{name}/**"
            if name == "dimensions":
                routes.extend([
                    # WebSocket 路由需要显式覆盖精确端点和子路径，保证认证令牌能到达三维服务。
                    {"id": "dimensions-websocket-test148", "uri": f"ws://127.0.0.1:{upstream}",
                     "predicates": ["Path=/dimensions/ws,/dimensions/ws/**"],
                     "filters": ["RemoveRequestHeader=x-bot-user"]},
                ])
                # 由同一清单生成精确路径和重写规则，保证分包请求优先交给发布票据校验。
                preview_actions = ("resources", "file", "sceneBasic", "threeD", "twoD", "dependenciesByinstances")
                preview_suffixes = ("", *(f"/{action}" for action in preview_actions))
                preview_paths = [
                    f"/api/{platform}/dim3d/scene/publication/preview{suffix}"
                    for platform in ("operation", "tenant/web")
                    for suffix in preview_suffixes
                ]
                preview_pattern = "|".join(preview_actions)
                routes.append({
                    "id": "dim3d-ticket-preview-compat-test148", "order": -2,
                    "uri": f"http://127.0.0.1:{upstream}",
                    "predicates": ["Path=" + ",".join(preview_paths)],
                    "filters": ["RemoveRequestHeader=x-bot-user",
                                rf"RewritePath=^/api/(?:operation|tenant/web)/dim3d/(?<path>scene/publication/preview(?:/(?:{preview_pattern}))?)$, "
                                r"/admin-api/dim3d/$\{path}"],
                })
                for platform, public_prefix in (("operation", "/api/operation"), ("tenant", "/api/tenant/web")):
                    public_root = f"{public_prefix}/dim3d"
                    paths = ("model/**", "model-imports/**", "resource/uploadConvert", "resource/info/{id}",
                             "icon/**", "template/**", "scene/**")
                    # 三维平台路由先于通用兼容路由命中，登录身份由下游核验。
                    routes.append({
                        "id": f"{platform}-dim3d-platform-test148", "order": -1,
                        "uri": f"http://127.0.0.1:{upstream}",
                        "predicates": ["Path=" + ",".join(f"{public_root}/{path}" for path in paths)],
                        "filters": ["RemoveRequestHeader=x-bot-user",
                                    f"RewritePath={public_root}/(?<path>.*), /admin-api/dim3d/{platform}/" + r"$\{path}"],
                    })
                    routes.append({
                        "id": f"{platform}-dim3d-test148", "uri": f"http://127.0.0.1:{upstream}",
                        "predicates": [f"Path={public_root}/**"],
                        "filters": ["RemoveRequestHeader=x-bot-user",
                                    # 禁止客户端把内部模型端别作为通用转发的业务路径。
                                    f"RewritePath=^{public_root}/(?<path>(?!(?:operation|tenant)(?:/|$)).*), "
                                    r"/admin-api/dim3d/$\{path}"],
                    })
                predicates += ",/admin-api/dim3d/**"
            if name == "infra":
                # 图片文件入口只接受上传和单编号查询，避免扩大公共文件路由。
                for platform, segment in (("operation", "operation"), ("tenant", "tenant/web")):
                    root = f"/api/{segment}/resource/oss"
                    routes.append({
                        "id": f"{platform}-image-oss-platform-test148", "uri": f"http://127.0.0.1:{upstream}",
                        "predicates": [f"Path={root}/upload,{root}/listByIds/{{ids}}"],
                        "filters": ["RemoveRequestHeader=x-bot-user", f"RewritePath=^{root}/(?<path>.*)$, "
                                    f"/admin-api/infra/file/{platform}/resource/oss/" + r"$\{path}"],
                    })
                # 新适配控制器类映射至 /admin-api/infra/file/resource/oss，验证运行网关能到达。
                predicates += ",/admin-api/infra/file/resource/oss/upload,/admin-api/infra/file/resource/oss/listByIds/{ids}"
            routes.append({
                "id": f"{name}-test148",
                "uri": f"http://127.0.0.1:{upstream}",
                "predicates": [predicates],
                # 外部请求不能借内部机器人请求头绕过用户认证。
                "filters": ["RemoveRequestHeader=x-bot-user"],
            })
        config["spring"]["cloud"]["gateway"] = {"routes": routes,
                                                        "x-forwarded": {"prefix-enabled": False}}
        # 文档精确路由与现场修复共用实现，重新生成配置后仍能列出已部署服务。
        enable_openapi(config)
    else:
        config["spring"]["datasource"] = {"dynamic": {
            "primary": "master",
            "datasource": {"master": {
                # 数据库端口可独立指定，避免误连服务器已有的 MariaDB 或 MySQL 实例。
                "url": f"jdbc:mysql://127.0.0.1:{int(os.environ.get('WX_DB_PORT', '13306'))}/{os.environ.get('WX_DB_NAME', 'wx_editor')}?useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true&nullCatalogMeansCurrent=true&rewriteBatchedStatements=true",
                "username": "wx_editor_test148",
                "password": "${WX_DB_PASSWORD}",
                "driver-class-name": "com.mysql.cj.jdbc.Driver",
            }},
            "druid": {"initial-size": 1, "min-idle": 1, "max-active": 10},
        }}
        config["spring"]["data"] = {"redis": {
            "host": "127.0.0.1", "port": "${WX_REDIS_PORT:16380}", "database": 0,
            "password": "${WX_REDIS_PASSWORD}", "repositories": {"enabled": False},
        }}
        config["spring"]["kafka"] = {"bootstrap-servers": "127.0.0.1:9092",
                                     "listener": {"auto-startup": False, "missing-topics-fatal": False}}
        config["spring"]["boot"] = {"admin": {"client": {"enabled": False}, "context-path": "/admin"}}
        config["xxl"] = {"job": {"enabled": False, "accessToken": "${WX_RUNTIME_SECRET}"}}
        config["wx"]["security"] = {"mock-enable": False}
        config["wx"]["captcha"] = {"enable": False}
        config["wx"]["access-log"] = {"enable": False}
        config["wx"]["tenant"]["enable"] = True
        config["wx"]["message-data"] = {"speed": 1}
        # 密码登录依赖社交服务的工厂对象，但本次不配置任何第三方登录渠道。
        config["justauth"] = {"enabled": True, "type": {}}
        config["wx"]["mp"] = {"app-id": "wx-test148", "secret": "${WX_RUNTIME_SECRET}"}
        config["wx"]["miniapp"] = {"appid": "wx-test148", "secret": "${WX_RUNTIME_SECRET}"}
        config["minio"] = {
            "url": "http://127.0.0.1:9000", "accessKey": "${WX_MINIO_ACCESS_KEY}",
            "secretKey": "${WX_MINIO_SECRET_KEY}", "bucketName": "wx-art-test148",
            "expiry": 1, "breakpointTime": 1,
        }
        # 平台租户是受信服务配置，不从资源请求或任意角色名推导。
        config.setdefault("dim3d", {}).setdefault("resource", {})["platform-tenant-id"] = 1
        config["dim3d"]["resource"]["download-endpoint"] = "https://192.168.10.148:9444"
        config["dim3d"]["resource"]["upload-endpoint"] = "https://192.168.10.148:9445"
        # 使用部署环境显式控制导入入口及工作线程，重建配置后保留同一组转换参数。
        model_import = config["dim3d"].setdefault("model-import", {})
        model_import_defaults = {
            "enabled": "${WX_MODEL_IMPORT_ENABLED:false}",
            "worker-enabled": "${WX_MODEL_IMPORT_WORKER_ENABLED:false}",
            "converter-url": "${WX_MODEL_IMPORT_CONVERTER_URL:}",
            "app-compatibility": "${WX_MODEL_IMPORT_APP_COMPATIBILITY:}",
            "converter-timeout-ms": "${WX_MODEL_IMPORT_TIMEOUT_MS:960000}",
            "converter-max-archive-bytes": "${WX_MODEL_IMPORT_MAX_ARCHIVE_BYTES:2147483648}",
        }
        for key, value in model_import_defaults.items():
            model_import.setdefault(key, value)
        config["server-path"] = "/admin-api/dimensions"
        config["file-save-path"] = "/data/web/"
        config["file-save-temporary-path"] = "/data/template/"
        config["file-save-img-path"] = "/data/images/"
        config["project-name-prefix"] = "wx"
        config["batch-conversion-actuality-path"] = "/data/batch/"
        config["material-path"] = "/data/material/"
        # 保留已合并的转换地址和资源端点；重建 dim3d 根节点会丢失上传、下载配置。
        config["ptc"] = {"license": {"start-check": False, "verify-system-switch": True,
                                      "license-path": "/data/license/license.lic"}}
        config["preview"] = {"base-url": "http://192.168.10.148:12522",
                             "2d": {"base-url": "${preview.base-url}/babylonWeb/editor"},
                             "3d": {"base-url": "${preview.base-url}/web/#/scenePreview"}}
        if service == "infra":
            config["spring"]["datasource"]["dynamic"]["datasource"]["master"]["name"] = "wx_editor"
    path = OUT / f"{service}.yaml"
    path.write_text("# 测试服务器独立配置；密钥仅通过服务器环境变量注入。\n" +
                    yaml.safe_dump(config, allow_unicode=True, sort_keys=False), encoding="utf-8")
    print(f"generated {path}")
