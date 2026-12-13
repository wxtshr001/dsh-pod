"""Prepare a private DSH Pod Android source export, never a live checkout.

Limit automatic network activity to the fork's own distribution policy. Keep
user-requested marketplace, forum, sharing and runtime connections intact.
"""
import json
from pathlib import Path


_RUN_INFO = """import 'package:flutter/widgets.dart';

const runUpstream = 'DSH Go · ccch1mneyyy';
const runUpstreamUrl = 'https://github.com/ccch1mneyyy/dsh-Go';
const runSourceUrl = String.fromEnvironment('DSH_POD_SOURCE_URL');

bool runChinese(BuildContext context) => Localizations.localeOf(context).languageCode == 'zh';

String runNotice(BuildContext context) => runChinese(context)
    ? 'DSH Pod 是基于 DSH Go 的独立衍生版，非原作者或 DeepSeek 官方出品。请从提供此安装包的渠道获取同版源码和更新。'
    : 'DSH Pod is an independent fork of DSH Go, unaffiliated with its author or DeepSeek. '
      'Get matching source and updates from the distributor of this APK.';
"""

_ABOUT = """          title: runChinese(context) ? '开源与署名' : 'Source and credits',
          children: [
            _authorLink(context, ref, 'run-upstream',
                runChinese(context) ? '上游项目与原作者' : 'Upstream project and author',
                runUpstream, runUpstreamUrl),
            if (runSourceUrl.startsWith('https://'))
              _authorLink(context, ref, 'run-source',
                  runChinese(context) ? '本版本源码' : 'Source for this version',
                  'DSH Pod · AGPL-3.0', runSourceUrl),
            SettingsTile(
              title: 'DSH Pod · AGPL-3.0',
              subtitle: runNotice(context),
              chevron: false,
            ),
          ],
        ),
"""

_CHANNELS = """            title: runChinese(context) ? '上游项目与原作者' : 'Upstream project and author',
            children: [
              _channelTile(
                context,
                ref,
                key: 'run-upstream',
                title: runUpstream,
                subtitle: runUpstreamUrl,
                url: runUpstreamUrl,
              ),
            ],
          ),
        ),
"""


def stage_services(root: Path):
    root = Path(root).resolve()
    if (root / ".git").exists():
        raise ValueError("refusing to rewrite a live checkout")
    app = root / "app"
    lib = app / "lib"
    info = lib / "state/pod_info.dart"
    if info.exists():
        raise ValueError("DSH Pod services already staged")
    pending = {info: _RUN_INFO}

    def edit(path, *changes):
        # All markers are against the pinned revision. Fail before writing on drift.
        file = lib / (path + ".dart") if isinstance(path, str) else path
        text = file.read_text(encoding="utf-8")
        for marker, replacement in changes:
            if isinstance(marker, tuple):
                start, end = marker
                i = text.index(start)
                j = text.index(end, i + len(start)) if end else len(text)
                text = text[:i] + replacement + text[j:]
            else:
                if text.count(marker) != 1:
                    raise ValueError(f"{file}: expected one occurrence of {marker!r}")
                text = text.replace(marker, replacement)
        pending[file] = text

    # No update endpoints, including the fallback GitHub API and mirrors.
    edit("state/update_state", ("=> defaultUpdateSources()", "=> const UpdateSources(useGithubApi: false, mirrors: [])"))
    edit("ui/shell/home_shell",
         ("import '../update/update_launch_check.dart';\n", ""),
         (("                      // Daily update check", "                      // The voice model"), ""))
    edit("ui/chat/chat_list",
         ("import '../update/update_sheet.dart' show checkForUpdates;\n", ""),
         ("show HostKind, HostRef, activeHostProvider", "show HostRef, activeHostProvider"),
         (("      if (code == 'CLIENT_UPGRADE_REQUIRED'", "      return widget.onSwitchModel"), ""))
    edit("ui/settings/index/spots", *((f"  Spots.{key},\n", "") for key in ("usageStats", "updateCheck", "updateAuto", "star")))
    edit("ui/settings/settings_screen",
         ("import '../../state/easter_egg_state.dart';\n", ""),
         ("import 'stargazer_plaque.dart' show StargazerHubPill, WhaleIslandSettingsBanner;\n", ""),
         ("import '../update/update_tiles.dart' show UpdateBadge;\n", ""),
         ("    final newVersion = update.hasUpdate && !update.isSkipped;\n", ""),
         ("        if (slim.shows(SlimFeature.whaleIsland)) const WhaleIslandSettingsBanner(),\n", ""),
         (("              value: newVersion", "Text(update.current.name"), "              value: "))
    edit("state/star_prompt", ("bool.fromEnvironment('DSH_STAR_PROMPT')", "false"))
    edit("ui/shell/visit_calendar",
         ("import '../../state/github_stars_state.dart';\n", ""),
         ("import '../common/pressable.dart';\n", ""),
         ("import '../star/star_prompt_dialog.dart' show openStarProject;\n", ""),
         ("      unawaited(ref.read(githubStarsProvider.notifier).refresh());\n", ""),
         ("    final stars = ref.watch(githubStarsProvider);\n", ""),
         (("                  if (stars != null) ...[", "\n                ],\n"), ""))

    # UsageBuild also gates the upgrade notice. Marketplace installs use a
    # separate opt-out preference which defaults to true even in debug builds.
    edit("usage/usage_net",
         ("import 'package:flutter/foundation.dart';\n", ""),
         (("/// Whether this build counts", "/// One POST;"),
          "abstract final class UsageBuild {\n  static bool active = false;\n}\n\n"))
    edit("state/market_stats",
         ("import '../usage/usage_stats.dart';\n", ""),
         (("  /// Checks whether anonymous telemetry", "  /// Low-frequency on-demand sync"),
          "  // No automatic install reports in DSH Pod.\n  Future<void> reportInstall(String target) async {}\n\n"))
    edit("ui/settings/privacy_page", ("import 'usage_stats_section.dart';\n", ""), ("        const UsageStatsSection(),\n", ""))
    edit("ui/onboarding/welcome_page",
         ("import 'usage_notice_row.dart';\n", ""),
         ("        const FadeSlideIn(delay: Duration(milliseconds: 280), child: UsageNoticeRow()),\n", ""))

    edit("ui/settings/about_page",
         (("// About DSH Go", "import 'dart:async';"), ""),
         ("import '../../feel/feel.dart';", "import '../../state/pod_info.dart';"),
         ("import '../../state/easter_egg_state.dart';\n", ""),
         ("import '../star/star_prompt_dialog.dart' show openStarProject;\n", ""),
         (("import '../update/update_tiles.dart';", "import 'settings_widgets.dart';"), ""),
         ("import 'stargazer_plaque.dart';\n", ""),
         ("        const StargazerPlaqueCard(),\n", ""),
         (("            const AppUpdateTiles(),", "            SettingsTile(\n              spot: Spots.licenses,"), ""),
         ("applicationLegalese: AppInfo.disclaimer,", "applicationLegalese: runNotice(context),"),
         (("          title: l10n.hubAboutAuthor,", "        Padding(\n"), _ABOUT),
         ("    String url, {\n    VoidCallback? onVisited,\n  }) => Semantics(", "    String url,\n  ) => Semantics("),
         ("        onVisited?.call();\n", ""),
         (("/// The author's name row:", None), ""))
    edit("ui/onboarding/official_channels_page",
         (("// First-launch", "import 'dart:async';"), ""),
         ("import '../../state/app_info.dart';", "import '../../state/pod_info.dart';"),
         (("/// Full-screen official-channels", "class OfficialChannelsPage"), ""),
         ("title: l10n.shellOfficialChannelsTitle,", "title: 'DSH Pod · AGPL-3.0',"),
         ("message: l10n.shellOfficialChannelsMessage,", "message: runNotice(context),"),
         (("            title: l10n.shellOfficialDownloadSection,", "        const Spacer(flex: 2),"), _CHANNELS),
         ("          index: 3,", "          index: 2,"))

    # The upstream community feed can restore a feedback link after first launch.
    edit("state/community_state", ("=> defaultCommunitySources()", "=> const <CommunitySource>[]"))
    edit("ui/community/community_page",
         ("import '../../state/app_info.dart';", "import '../../state/pod_info.dart';"),
         ("import '../share/share_content.dart' show dshGoProjectUrl;\n", ""),
         ("title: const Text(AppInfo.name)", "title: const Text(runUpstream)"),
         ("openCommunityLink(context, dshGoProjectUrl)", "openCommunityLink(context, runUpstreamUrl)"))
    community = app / "assets/community/community.json"
    data = json.loads(community.read_text(encoding="utf-8"))
    data.update(groups=[], updates=[], tagline="AGPL-3.0")
    pending[community] = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    header = app / "assets/skills/dsh-go-ui/example-header.json"
    data = json.loads(header.read_text(encoding="utf-8"))
    actions = data["composer"]["quickActions"]
    actions[:] = [a for a in actions if a["action"]["type"] != "link"]
    pending[header] = json.dumps(data, ensure_ascii=False, indent=2) + "\n"

    # Keep built-in Android support answers in sync with the fork's UI.
    edit("ui/settings/slim_mode_section",
         ("for (final feature in SlimFeature.values)", "for (final feature in SlimFeature.values.where((f) => f != SlimFeature.whaleIsland))"))
    skills = app / "assets/skills"
    # pod_identity.guide_copy replaces the About section and companion guide later.
    guide = skills / "dsh-go-guide"
    for lang in ("zh", "en"):
        zh = lang == "zh"
        edit(guide / f"{lang}-10-settings.md",
             (("  - **发送匿名使用统计**" if zh else "  - **Send anonymous usage stats**", "\n"), ""),
             ("、**鲸屿卡片**（设置首页顶上那张）" if zh else ", **Whale Island card** (the one atop Settings)", ""))
        edit(guide / f"{lang}-11-faq.md",
             (("<!-- nav: commonSettings,hubPrivacy,usageStatsTitle -->", "## 本机文字识别" if zh else "## Local text recognition"),
              "DSH Pod 已关闭上游应用用量统计和插件自动安装计数上报。模型、分享、社区和第三方 SDK 可能独立联网。\n\n" if zh else
              "DSH Pod disables upstream app usage and automatic install reports. Models, sharing, community and third-party SDKs can connect separately.\n\n"),
             ("，不受上方匿名统计开关控制" if zh else " independently of the anonymous stats switch above", ""))
        edit(guide / f"{lang}-01-chat.md", ("与项目 GitHub Star 计数" if zh else ", and live GitHub Star count", ""))
    edit(skills / "dsh-go-support/SKILL.md",
         (("- 先看 App 里能不能直接更新", "- 安装包解析失败"),
          "- DSH Pod 不自动检查上游版本。请从本安装包的提供者获取同签名更新，避免为升级而卸载并丢失数据。\n"),
         ("完整诊断包（zip）让用户自己附到 GitHub issue 或发给维护者", "完整诊断包（zip）仅由用户检查脱敏后自行交给 DSH Pod 维护者，不要发到上游"))

    # A shared card must not advertise the upstream APK as this fork. Retain
    # the QR for actual plugin links and explicitly requested hosted shares.
    edit("ui/share/share_content",
         ("import '../../update/update_config.dart' show updateRepo;\n", ""),
         ("const dshGoProjectUrl = 'https://github.com/$updateRepo';", "const dshGoProjectUrl = '';"))
    edit("ui/share/share_card", ("qrFor(String link) {", "qrFor(String link) {\n    if (link.isEmpty) return null;"))
    edit("ui/share/share_entry", ("    appL10n.viewSharePhoneInstall(dshGoProjectUrl),\n", ""))
    for file in (lib / "share_code/replay_viewer.g.dart", root / "site/share/viewer.js"):
        if file.is_file():
            edit(file,
                 (("    if (opts.download !== false) {", "    if (opts.fileText)"), ""),
                 (("      var dl = el('a', 'dv-btn dv-secondary', tr('download'));", "      card(host, errorText(e), null, dl);"), ""),
                 ("      card(host, errorText(e), null, dl);", "      card(host, errorText(e), null, null);"))

    license_file = root / "LICENSE"
    if not license_file.is_file():
        license_file = Path(__file__).resolve().parents[1] / "LICENSE"
    license_bytes = license_file.read_bytes()
    if b"GNU AFFERO GENERAL PUBLIC LICENSE" not in license_bytes:
        raise ValueError("AGPL-3.0 license required")
    edit(app / "pubspec.yaml",
         ("    - assets/licenses/unicode-15.0.txt", "    - assets/licenses/unicode-15.0.txt\n    - assets/licenses/AGPL-3.0.txt"))
    edit("ui/common/third_party_licenses",
         ("  final harmony = (os ?? Platform.operatingSystem) == 'ohos';",
          """  final harmony = (os ?? Platform.operatingSystem) == 'ohos';
  LicenseRegistry.addLicense(() async* {
    final agpl = await rootBundle.loadString('assets/licenses/AGPL-3.0.txt');
    yield LicenseEntryWithLineBreaks(<String>['DSH Pod'], agpl);
  });"""))
    for file, text in pending.items():
        file.write_text(text, encoding="utf-8", newline="\n")
    (app / "assets/licenses/AGPL-3.0.txt").write_bytes(license_bytes)

