#!/usr/bin/env python3
"""
ThingsLink Open SDK Maven Central 发布制品洁净与元数据合规守卫。

硬性断言：
1. 所有构建出的 .jar 与 -sources.jar 制品中严禁出现 com/things/link/ 平台服务端类或源码；
2. 所有制品中严禁出现任何 .sql 迁移脚本或数据库表原型文件；
3. 所有 POM 文件严禁声明 com.things.link 内部依赖；
4. 所有代码与制品严禁混入自部署买断或 .tcshreq/.tcshlic 离线签名授权逻辑；
5. Maven Central POM 元数据与发布边界合规：
   - 根 POM 与独立 BOM 均具备完整必填元数据（name/description/url/licenses/developers/scm）；
   - 全部子模块均具备非空 name/description，且版本号与根 POM、BOM 完全一致；
   - 根 POM 的 central-publishing-maven-plugin 显式通过 <excludeArtifacts> 排除 thingslink-open-sdk-examples；
   - examples/pom.xml 保持 maven.deploy.skip=true 且绝不设置 skipPublishing=true（防止末位模块误中断整个 Reactor 远端上传）；
   - 所有非 test 作用域依赖中绝不含 org.testcontainers、org.postgresql 或 com.things.link。
"""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET
import zipfile


POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}

FORBIDDEN_PATH_TOKENS = (
    "com/things/link/",
    "things-link-runtime",
)

FORBIDDEN_EXTENSIONS = (
    ".sql",
)

FORBIDDEN_LICENSE_TOKENS = (
    ".tcshreq",
    ".tcshlic",
    "SIGNED_LICENSE",
)

FORBIDDEN_NON_TEST_GROUPS = (
    "com.things.link",
    "org.testcontainers",
    "org.postgresql",
)


def _text(element: ET.Element, xpath: str) -> str:
    val = element.findtext(xpath, namespaces=POM_NS)
    return val.strip() if val else ""


def _check_central_metadata(root: ET.Element, label: str, failures: list[str]) -> None:
    for field in ("name", "description", "url"):
        if not _text(root, f"m:{field}"):
            failures.append(f"POM 缺少 Maven Central 必填元数据 <{field}>: {label}")

    licenses = root.findall("m:licenses/m:license", POM_NS)
    if not licenses or not any(_text(lic, "m:name") and _text(lic, "m:url") for lic in licenses):
        failures.append(f"POM 缺少 Maven Central 必填 <licenses>: {label}")

    developers = root.findall("m:developers/m:developer", POM_NS)
    if not developers or not any(_text(dev, "m:id") or _text(dev, "m:name") for dev in developers):
        failures.append(f"POM 缺少 Maven Central 必填 <developers>: {label}")

    scm = root.find("m:scm", POM_NS)
    if (
        scm is None
        or not _text(scm, "m:connection")
        or not _text(scm, "m:developerConnection")
        or not _text(scm, "m:url")
    ):
        failures.append(f"POM 缺少 Maven Central 必填 <scm> 字段: {label}")


def _check_non_test_dependencies(root: ET.Element, label: str, failures: list[str]) -> None:
    # 检查直接依赖（非 dependencyManagement）中的非 test 作用域依赖
    dep_sections = [root.find("m:dependencies", POM_NS)]
    dep_sections.extend(root.findall("m:profiles/m:profile/m:dependencies", POM_NS))
    for section in dep_sections:
        if section is None:
            continue
        for dep in section.findall("m:dependency", POM_NS):
            group_id = _text(dep, "m:groupId")
            artifact_id = _text(dep, "m:artifactId")
            scope = _text(dep, "m:scope") or "compile"
            if group_id.startswith("com.things.link"):
                failures.append(f"POM 违规声明内部平台依赖: {label} -> {group_id}:{artifact_id}")
            elif scope != "test" and any(
                group_id == banned or group_id.startswith(banned + ".")
                for banned in FORBIDDEN_NON_TEST_GROUPS
            ):
                failures.append(
                    f"POM 非 test 作用域违规引入测试/驱动依赖 (scope={scope}): {label} -> {group_id}:{artifact_id}"
                )

    # 同时检查 dependencyManagement 严禁出现 com.things.link
    for dep in root.findall("m:dependencyManagement/m:dependencies/m:dependency", POM_NS):
        group_id = _text(dep, "m:groupId")
        artifact_id = _text(dep, "m:artifactId")
        if group_id.startswith("com.things.link"):
            failures.append(f"POM dependencyManagement 违规声明内部平台依赖: {label} -> {group_id}:{artifact_id}")


def check_poms(sdk_root: Path) -> tuple[int, list[str]]:
    failures: list[str] = []
    pom_files = sorted(p for p in sdk_root.rglob("pom.xml") if "target" not in p.parts)
    root_pom_path = sdk_root / "pom.xml"
    bom_pom_path = sdk_root / "thingslink-open-sdk-bom" / "pom.xml"
    examples_pom_path = sdk_root / "examples" / "pom.xml"

    root_tree = ET.parse(root_pom_path)
    root_el = root_tree.getroot()
    expected_version = _text(root_el, "m:version")
    if not expected_version:
        failures.append("根 pom.xml 缺少 <version>")

    _check_central_metadata(root_el, "pom.xml", failures)

    if not bom_pom_path.is_file():
        failures.append("缺少独立 BOM 文件: thingslink-open-sdk-bom/pom.xml")
    else:
        bom_el = ET.parse(bom_pom_path).getroot()
        _check_central_metadata(bom_el, "thingslink-open-sdk-bom/pom.xml", failures)

    for pom in pom_files:
        rel = str(pom.relative_to(sdk_root))
        text = pom.read_text(encoding="utf-8")
        # 允许根 POM 的 enforcer bannedDependencies 规则文本本身提及 com.things.link:*
        for idx, line in enumerate(text.splitlines(), start=1):
            stripped = line.strip()
            if "<groupId>com.things.link</groupId>" in stripped:
                failures.append(f"POM 违规引入内部平台依赖: {rel}:{idx}")

        el = ET.parse(pom).getroot()
        if not _text(el, "m:name"):
            failures.append(f"子模块 POM 缺少非空 <name>: {rel}")
        if not _text(el, "m:description"):
            failures.append(f"子模块 POM 缺少非空 <description>: {rel}")

        own_version = _text(el, "m:version")
        parent_version = _text(el, "m:parent/m:version")
        effective_version = own_version or parent_version
        if expected_version and effective_version != expected_version:
            failures.append(
                f"POM 版本漂移: {rel} 版本为 '{effective_version}'，与根 POM 版本 '{expected_version}' 不一致"
            )
        if own_version and parent_version and own_version != parent_version:
            failures.append(
                f"POM 子模块显式版本与父版本不一致: {rel} ({own_version} != {parent_version})"
            )

        _check_non_test_dependencies(el, rel, failures)

    # 校验根 POM central-publishing-maven-plugin 显式通过 <excludeArtifacts> 排除 thingslink-open-sdk-examples
    examples_excluded_in_root = False
    for plugin in root_el.findall(".//m:plugin", POM_NS):
        if (
            _text(plugin, "m:groupId") == "org.sonatype.central"
            and _text(plugin, "m:artifactId") == "central-publishing-maven-plugin"
        ):
            excluded = {
                (item.text or "").strip()
                for item in plugin.findall("m:configuration/m:excludeArtifacts/m:excludeArtifact", POM_NS)
            }
            if "thingslink-open-sdk-examples" in excluded:
                examples_excluded_in_root = True
                break
    if not examples_excluded_in_root:
        failures.append(
            "根 pom.xml 的 central-publishing-maven-plugin 必须配置 "
            "<excludeArtifacts><excludeArtifact>thingslink-open-sdk-examples</excludeArtifact></excludeArtifacts>"
        )

    # 校验 examples/pom.xml 保持 maven.deploy.skip=true 且绝不设置 skipPublishing=true
    if not examples_pom_path.is_file():
        failures.append("缺少示例模块 POM: examples/pom.xml")
    else:
        ex_el = ET.parse(examples_pom_path).getroot()
        if _text(ex_el, "m:properties/m:maven.deploy.skip").lower() != "true":
            failures.append("examples/pom.xml 必须配置 <maven.deploy.skip>true</maven.deploy.skip>")
        for plugin in ex_el.findall(".//m:plugin", POM_NS):
            if (
                _text(plugin, "m:groupId") == "org.sonatype.central"
                and _text(plugin, "m:artifactId") == "central-publishing-maven-plugin"
                and _text(plugin, "m:configuration/m:skipPublishing").lower() == "true"
            ):
                failures.append(
                    "examples/pom.xml 严禁设置 <skipPublishing>true</skipPublishing>"
                    "（会导致 central-publishing-maven-plugin 跳过整个 Reactor 上传），应由根 POM <excludeArtifacts> 排除"
                )
                break

    return len(pom_files), failures


def check_jars(sdk_root: Path) -> tuple[int, list[str]]:
    failures: list[str] = []
    jar_files = sorted(p for p in sdk_root.rglob("target/*.jar") if not p.name.endswith("-tests.jar"))
    if not jar_files:
        return 0, ["未找到任何构建产物 JAR，请先执行 ./mvnw clean verify"]

    for jar_path in jar_files:
        rel_jar = jar_path.relative_to(sdk_root)
        with zipfile.ZipFile(jar_path, "r") as zf:
            for entry in zf.namelist():
                lower = entry.lower()
                for token in FORBIDDEN_PATH_TOKENS:
                    if token in lower:
                        failures.append(f"JAR 包含禁止的平台内核条目: {rel_jar} -> {entry}")
                for ext in FORBIDDEN_EXTENSIONS:
                    if lower.endswith(ext):
                        failures.append(f"JAR 包含禁止的 SQL 文件: {rel_jar} -> {entry}")
                if lower.endswith(".java") or lower.endswith(".yml") or lower.endswith(".properties"):
                    content = zf.read(entry).decode("utf-8", errors="ignore")
                    for lic_token in FORBIDDEN_LICENSE_TOKENS:
                        if lic_token in content:
                            failures.append(f"源码包含禁止的自部署离线授权标识 ({lic_token}): {rel_jar} -> {entry}")
    return len(jar_files), failures


def main() -> int:
    sdk_root = Path(__file__).resolve().parent.parent
    pom_count, failures = check_poms(sdk_root)
    jar_count, jar_failures = check_jars(sdk_root)
    failures.extend(jar_failures)

    if failures:
        print("[FAIL] ThingsLink Open SDK 制品洁净与发布合规守卫发现违规项:", file=sys.stderr)
        for item in failures:
            print(f"  - {item}", file=sys.stderr)
        return 1

    print(
        f"[PASS] ThingsLink Open SDK 制品洁净与 Maven Central 合规守卫通过："
        f"已扫描 {jar_count} 个 JAR/Sources/Javadoc 制品与 {pom_count} 个 POM，"
        f"元数据/版本/发布隔离齐全，零 com.things.link 内核类、零 .sql 表原型、零非测试依赖泄漏、零离线授权代码。"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
