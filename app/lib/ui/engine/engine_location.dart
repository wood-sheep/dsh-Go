import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../../state/engine_control.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';

/// 「运行位置」: proot (no container) or the managed Droidspaces container.
/// Switching stops the engine, changes the launch method and starts it again.
class EngineLocationSection extends ConsumerWidget {
  const EngineLocationSection({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final status = ref.watch(localRuntimeProvider).status;
    final droidspaces = status.droidspacesEngineEnabled == true;
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    final busy = status.phase == RuntimePhase.starting ||
        status.phase == RuntimePhase.running ||
        status.phase == RuntimePhase.stopping;
    return SettingsSection(
      title: zh ? '运行位置' : 'Runtime location',
      children: [
        SettingsTile(
          icon: Icons.layers_outlined,
          title: droidspaces ? 'Droidspaces' : (zh ? 'proot 兼容' : 'proot'),
          subtitle: droidspaces
              ? (zh ? '独立 Linux 容器 · 需要 Root' : 'Isolated Linux container · root required')
              : (zh ? '无容器 · 免 Root' : 'No container · no root required'),
          value: Text(busy ? (zh ? '运行中' : 'Running') : (zh ? '切换' : 'Switch')),
          onTap: () => _choose(context, ref, droidspaces),
        ),
      ],
    );
  }

  Future<void> _choose(BuildContext context, WidgetRef ref, bool current) async {
    final picked = await showModalBottomSheet<bool>(
      context: context,
      showDragHandle: true,
      builder: (context) {
        final zh = Localizations.localeOf(context).languageCode == 'zh';
        return SafeArea(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              ListTile(
                leading: const Icon(Icons.shield_outlined),
                title: Text(zh ? '无容器 · proot 兼容' : 'proot'),
                subtitle: Text(zh ? '直接在本机运行，免 Root' : 'Runs directly on the phone; no root'),
                trailing: current ? null : const Icon(Icons.check_circle),
                onTap: () => Navigator.pop(context, false),
              ),
              ListTile(
                leading: const Icon(Icons.inventory_2_outlined),
                title: const Text('Droidspaces'),
                subtitle: Text(zh ? '独立 Linux 容器，需要 Root' : 'Isolated Linux container; root required'),
                trailing: current ? const Icon(Icons.check_circle) : null,
                onTap: () => Navigator.pop(context, true),
              ),
            ],
          ),
        );
      },
    );
    if (picked == null || picked == current || !context.mounted) return;
    final status = ref.read(localRuntimeProvider).status;
    if (status.phase == RuntimePhase.starting ||
        status.phase == RuntimePhase.running ||
        status.phase == RuntimePhase.stopping) {
      final ok = await showDialog<bool>(
        context: context,
        builder: (context) {
          final zh = Localizations.localeOf(context).languageCode == 'zh';
          return AlertDialog(
            title: Text(zh ? '切换运行位置？' : 'Switch runtime location?'),
            content: Text(
              zh ? '会先停止当前引擎，当前对话会中断，然后启动新的运行位置。' : 'The current engine stops, the current conversation is interrupted, and the new location starts.',
            ),
            actions: [
              TextButton(onPressed: () => Navigator.pop(context, false), child: Text(zh ? '取消' : 'Cancel')),
              FilledButton(onPressed: () => Navigator.pop(context, true), child: Text(zh ? '停止并切换' : 'Stop and switch')),
            ],
          );
        },
      );
      if (ok != true || !context.mounted) return;
    }

    final container = ProviderScope.containerOf(context, listen: false);
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    unawaited(
      showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (context) => PopScope(
          canPop: false,
          child: AlertDialog(
            content: Row(
              children: [
                const SizedBox.square(dimension: 22, child: CircularProgressIndicator(strokeWidth: 2)),
                const SizedBox(width: 16),
                Expanded(child: Text(zh ? '正在切换运行位置并启动引擎…' : 'Switching location and starting the engine…')),
              ],
            ),
          ),
        ),
      ),
    );
    try {
      await EngineControl.switchLaunchLocation(container, droidspaces: picked);
      if (!context.mounted) return;
      Navigator.of(context, rootNavigator: true).pop();
      showBriefNotice(context, picked ? (zh ? '已切换到 Droidspaces' : 'Switched to Droidspaces') : (zh ? '已切换到 proot' : 'Switched to proot'));
    } catch (_) {
      if (!context.mounted) return;
      Navigator.of(context, rootNavigator: true).pop();
      showBriefNotice(context, zh ? '切换失败，请查看引擎日志' : 'Switch failed; see the engine log');
    }
  }
}
