"""Add a Pod-only opt-in to the pinned DSH environment chooser."""
from pathlib import Path


def splice(path, anchor, replacement):
    source = path.read_text(encoding='utf8')
    if source.count(anchor) != 1:
        raise ValueError('unexpected pinned DEX setup template: ' + anchor)
    path.write_text(source.replace(anchor, replacement), encoding='utf8', newline='\n')


def stage_dex_setup(root):
    if (root / '.git').exists():
        raise ValueError('refusing to rewrite a live checkout')
    plugin = root / 'app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimePlugin.kt'
    splice(plugin, '            "getStatus" -> result.success(controller.status())',
           '''            "getStatus" -> result.success(controller.status())
            "requestPodDexTools" -> {
                if (PodBootstrap.requestDexTools(appContext)) result.success(null)
                else result.error("dex_setup_request_failed", null, null)
            }''')
    chooser = root / 'app/lib/ui/onboarding/runtime_choice.dart'
    splice(chooser, "import 'package:flutter/material.dart';",
           """import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:url_launcher/url_launcher.dart';""")
    splice(chooser, '  RuntimeOption? _picked;',
           '''  RuntimeOption? _picked;
  bool _dex = false;
  bool _requesting = false;

  Future<void> _chooseDex(bool enabled) async {
    if (!enabled) {
      setState(() => _dex = false);
      return;
    }
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    final ok = await showDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        title: Text(zh ? '下载 DEX 编译工具链？' : 'Download DEX compiler tools?'),
        content: Text(zh
            ? '环境准备后下载约 321 MB，仅在本机使用。继续表示你接受 Android SDK 许可协议。'
            : 'Downloads about 321 MB after setup, for local use. Continue only if you accept the Android SDK license.'),
        actions: [
          TextButton(
            onPressed: () async {
              await launchUrl(Uri.parse('https://developer.android.com/studio/terms'),
                  mode: LaunchMode.externalApplication);
            },
            child: Text(zh ? '查看许可' : 'Read license'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(dialog, false),
            child: Text(zh ? '取消' : 'Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(dialog, true),
            child: Text(zh ? '接受并下载' : 'Accept and download'),
          ),
        ],
      ),
    );
    if (mounted && ok == true) setState(() => _dex = true);
  }

  Future<void> _continueLocal() async {
    if (!_dex || kIsWeb || defaultTargetPlatform != TargetPlatform.android) {
      widget.onLocal();
      return;
    }
    if (_requesting) return;
    setState(() => _requesting = true);
    try {
      await const MethodChannel('dsh/runtime').invokeMethod<void>('requestPodDexTools');
      if (mounted) widget.onLocal();
    } catch (_) {
      if (!mounted) return;
      final zh = Localizations.localeOf(context).languageCode == 'zh';
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(zh
          ? '无法登记工具链下载。可以取消勾选，先继续准备基础环境。'
          : 'Could not queue the download. Uncheck the option to continue with the base environment.')));
    } finally {
      if (mounted) setState(() => _requesting = false);
    }
  }''')
    splice(chooser, '        const Spacer(flex: 2),',
           '''        if (!kIsWeb && defaultTargetPlatform == TargetPlatform.android && selected == RuntimeOption.local)
          CheckboxListTile(
            key: const ValueKey('pod-dex-tools-opt-in'),
            dense: true,
            controlAffinity: ListTileControlAffinity.leading,
            title: Text(Localizations.localeOf(context).languageCode == 'zh'
                ? '同时下载 DEX 编译工具链'
                : 'Also download DEX compiler tools'),
            subtitle: Text(Localizations.localeOf(context).languageCode == 'zh'
                ? '可选 · 约 321 MB · 已打包的 DEX 无需下载'
                : 'Optional · about 321 MB · not needed to run existing DEX'),
            value: _dex,
            onChanged: _requesting ? null : (value) => _chooseDex(value == true),
          ),
        const Spacer(flex: 2),''')
    splice(chooser, 'RuntimeOption.local => widget.onLocal,', 'RuntimeOption.local => _requesting ? null : _continueLocal,')
