import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../../state/engine_control.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';

/// 「运行位置」: proot (no container) or one of the App-managed Droidspaces
/// containers. Selecting another location stops the engine, switches, and
/// starts it again.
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
    final title = droidspaces
        ? (status.droidspacesProfileName ?? 'Droidspaces')
        : (zh ? 'proot 兼容' : 'proot');
    final subtitle = droidspaces
        ? (status.droidspacesContainer ?? (zh ? '独立 Linux 容器 · 需要 Root' : 'Isolated container · root required'))
        : (zh ? '无容器 · 免 Root' : 'No container · no root required');
    return SettingsSection(
      title: zh ? '运行位置' : 'Runtime location',
      children: [
        SettingsTile(
          icon: Icons.layers_outlined,
          title: title,
          subtitle: subtitle,
          value: Text(busy ? (zh ? '运行中' : 'Running') : (zh ? '切换' : 'Switch')),
          onTap: () => _open(context, ref, status),
        ),
      ],
    );
  }

  Future<void> _open(BuildContext context, WidgetRef ref, RuntimeStatus status) async {
    final profiles = status.droidspacesProfiles;
    final droidspaces = status.droidspacesEngineEnabled == true;
    final choice = await showModalBottomSheet<_Choice>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      builder: (context) {
        final zh = Localizations.localeOf(context).languageCode == 'zh';
        return SafeArea(
          child: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                ListTile(
                  leading: const Icon(Icons.shield_outlined),
                  title: Text(zh ? '无容器 · proot 兼容' : 'proot · no container'),
                  subtitle: Text(zh ? '直接在本机运行，免 Root' : 'Runs directly on the phone; no root'),
                  trailing: droidspaces ? null : const Icon(Icons.check_circle),
                  onTap: () => Navigator.pop(context, const _Choice('proot')),
                ),
                if (profiles.isNotEmpty)
                  Padding(
                    padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
                    child: Align(
                      alignment: Alignment.centerLeft,
                      child: Text(zh ? 'Droidspaces 容器' : 'Droidspaces containers'),
                    ),
                  ),
                for (final profile in profiles)
                  ListTile(
                    leading: const Icon(Icons.inventory_2_outlined),
                    title: Text(profile.name),
                    subtitle: Text(
                      '${profile.container} · ${profile.installed ? (zh ? '已安装' : 'installed') : (zh ? '未安装' : 'not installed')}',
                    ),
                    onTap: droidspaces && profile.active
                        ? null
                        : () => Navigator.pop(context, _Choice('profile', profile: profile)),
                    trailing: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        if (profile.active) const Icon(Icons.check_circle),
                        PopupMenuButton<String>(
                          onSelected: (value) => Navigator.pop(context, _Choice(value, profile: profile)),
                          itemBuilder: (context) => [
                            if (profile.active)
                              PopupMenuItem(value: 'stop', child: Text(zh ? '关闭容器' : 'Stop container')),
                            PopupMenuItem(value: 'rename', child: Text(zh ? '重命名' : 'Rename')),
                            if (!profile.active)
                              PopupMenuItem(value: 'delete', child: Text(zh ? '删除容器' : 'Delete container')),
                          ],
                        ),
                      ],
                    ),
                  ),
                ListTile(
                  leading: const Icon(Icons.add_circle_outline),
                  title: Text(zh ? '新建 Droidspaces 容器' : 'New Droidspaces container'),
                  subtitle: Text(zh ? '独立运行环境，需要 Root，约多占 900 MB' : 'Isolated runtime, root required, about 900 MB more'),
                  onTap: () => Navigator.pop(context, const _Choice('new')),
                ),
                ListTile(
                  leading: const Icon(Icons.search),
                  title: Text(zh ? '发现已有 DSH 容器' : 'Find existing DSH containers'),
                  subtitle: Text(zh ? '扫描已安装 DSH Go 的现有容器，一键适配' : 'Scan existing containers with DSH Go and adopt one'),
                  onTap: () => Navigator.pop(context, const _Choice('discover')),
                ),
                const SizedBox(height: 12),
              ],
            ),
          ),
        );
      },
    );
    if (choice == null || !context.mounted) return;
    final container = ProviderScope.containerOf(context, listen: false);
    final zh = Localizations.localeOf(context).languageCode == 'zh';
    switch (choice.kind) {
      case 'proot':
        if (!droidspaces) return;
        await _switch(context, container, zh: zh, droidspaces: false);
        break;
      case 'profile':
        final profile = choice.profile;
        if (profile == null) return;
        if (droidspaces && profile.active) return;
        await _switch(context, container, zh: zh, droidspaces: true, profileId: profile.id, installIfNeeded: false);
        break;
      case 'new':
        if (status.phase.isBusy || status.phase == RuntimePhase.running) {
          if (context.mounted) showBriefNotice(context, zh ? '请先停止引擎再新建容器' : 'Stop the engine before creating a container');
          return;
        }
        final name = await _nameDialog(
          context,
          title: zh ? '新建容器' : 'New container',
          initial: 'Droidspaces ${profiles.length + 1}',
          confirm: zh ? '创建并启动' : 'Create and start',
        );
        if (name == null || !context.mounted) return;
        try {
          final created = await ref.read(runtimeBridgeProvider).createDroidspacesProfile(name);
          if (!context.mounted) return;
          await _switch(context, container, zh: zh, droidspaces: true, profileId: created.id);
        } catch (_) {
          if (context.mounted) showBriefNotice(context, zh ? '创建容器失败' : 'Could not create the container');
        }
        break;
      case 'discover':
        if (status.phase.isBusy || status.phase == RuntimePhase.running) {
          if (context.mounted) showBriefNotice(context, zh ? '请先停止引擎再发现容器' : 'Stop the engine before scanning');
          return;
        }
        await _discover(context, ref, zh);
        break;
      case 'stop':
        await container.read(localRuntimeProvider.notifier).stop();
        if (context.mounted) showBriefNotice(context, zh ? '容器已关闭' : 'Container stopped');
        break;
      case 'rename':
        final profile = choice.profile;
        if (profile == null) return;
        if (status.phase.isBusy || status.phase == RuntimePhase.running) {
          if (context.mounted) showBriefNotice(context, zh ? '请先停止引擎再重命名' : 'Stop the engine before renaming');
          return;
        }
        final name = await _nameDialog(
          context,
          title: zh ? '重命名容器' : 'Rename container',
          initial: profile.name,
          confirm: zh ? '保存' : 'Save',
        );
        if (name == null || !context.mounted) return;
        try {
          await ref.read(runtimeBridgeProvider).renameDroidspacesProfile(profile.id, name);
          if (context.mounted) showBriefNotice(context, zh ? '已重命名' : 'Renamed');
        } catch (_) {
          if (context.mounted) showBriefNotice(context, zh ? '重命名失败' : 'Rename failed');
        }
        break;
      case 'delete':
        final profile = choice.profile;
        if (profile == null) return;
        if (status.phase.isBusy || status.phase == RuntimePhase.running) {
          if (context.mounted) showBriefNotice(context, zh ? '请先停止引擎再删除' : 'Stop the engine before deleting');
          return;
        }
        final ok = await showDialog<bool>(
          context: context,
          builder: (context) => AlertDialog(
            title: Text(zh ? '删除容器？' : 'Delete container?'),
            content: Text(zh ? '会删除该容器的运行环境和数据，无法撤销。' : 'Its runtime and data are deleted. This cannot be undone.'),
            actions: [
              TextButton(onPressed: () => Navigator.pop(context, false), child: Text(zh ? '取消' : 'Cancel')),
              FilledButton(onPressed: () => Navigator.pop(context, true), child: Text(zh ? '删除' : 'Delete')),
            ],
          ),
        );
        if (ok != true || !context.mounted) return;
        try {
          await ref.read(runtimeBridgeProvider).deleteDroidspacesProfile(profile.id);
          if (context.mounted) showBriefNotice(context, zh ? '已删除容器' : 'Container deleted');
        } catch (_) {
          if (context.mounted) showBriefNotice(context, zh ? '删除失败：请先切换到其他位置' : 'Delete failed; switch away first');
        }
        break;
    }
  }

  Future<void> _discover(BuildContext context, WidgetRef ref, bool zh) async {
    List<Map<Object?, Object?>> found;
    try {
      found = await ref.read(runtimeBridgeProvider).listExistingDroidspaces();
    } catch (_) {
      if (context.mounted) showBriefNotice(context, zh ? '扫描失败：请确认 Root 权限和 Droidspaces' : 'Scan failed; check root and Droidspaces');
      return;
    }
    if (!context.mounted) return;
    if (found.isEmpty) {
      showBriefNotice(context, zh ? '没有找到带 DSH 标识的容器' : 'No container with DSH data found');
      return;
    }
    final picked = await showModalBottomSheet<Map<Object?, Object?>>(
      context: context,
      showDragHandle: true,
      builder: (context) => SafeArea(
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              for (final item in found)
                ListTile(
                  leading: const Icon(Icons.inventory_2_outlined),
                  title: Text(item['name'] as String? ?? ''),
                  subtitle: Text(item['rootfs'] as String? ?? ''),
                  enabled: item['adopted'] != true,
                  trailing: item['adopted'] == true ? const Icon(Icons.check) : null,
                  onTap: item['adopted'] == true ? null : () => Navigator.pop(context, item),
                ),
            ],
          ),
        ),
      ),
    );
    if (picked == null || !context.mounted) return;
    try {
      final profile = await ref.read(runtimeBridgeProvider).adoptDroidspacesContainer(
        name: picked['name'] as String? ?? '',
        container: picked['name'] as String? ?? '',
        rootfs: picked['rootfs'] as String? ?? '',
      );
      if (!context.mounted) return;
      final container = ProviderScope.containerOf(context, listen: false);
      await _switch(context, container, zh: zh, droidspaces: true, profileId: profile.id, installIfNeeded: false);
    } catch (_) {
      if (context.mounted) showBriefNotice(context, zh ? '适配失败：请查看 root 权限/容器状态' : 'Adopt failed; check root and container state');
    }
  }

  Future<void> _switch(
    BuildContext context,
    ProviderContainer container, {
    required bool zh,
    required bool droidspaces,
    String? profileId,
    bool installIfNeeded = true,
  }) async {
    final status = container.read(localRuntimeProvider).status;
    if (status.phase == RuntimePhase.starting ||
        status.phase == RuntimePhase.running ||
        status.phase == RuntimePhase.stopping) {
      final ok = await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(zh ? '切换运行位置？' : 'Switch runtime location?'),
          content: Text(zh ? '会先停止当前引擎，当前对话会中断，然后启动新的运行位置。' : 'The current engine stops, the current conversation is interrupted, and the new location starts.'),
          actions: [
            TextButton(onPressed: () => Navigator.pop(context, false), child: Text(zh ? '取消' : 'Cancel')),
            FilledButton(onPressed: () => Navigator.pop(context, true), child: Text(zh ? '停止并切换' : 'Stop and switch')),
          ],
        ),
      );
      if (ok != true || !context.mounted) return;
    }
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
    await Future<void>.delayed(const Duration(milliseconds: 100));
    try {
      if (droidspaces && profileId != null) {
        await EngineControl.switchToProfile(container, profileId, installIfNeeded: installIfNeeded);
      } else {
        await EngineControl.switchLaunchLocation(container, droidspaces: droidspaces);
      }
      if (!context.mounted) return;
      Navigator.of(context, rootNavigator: true).pop();
      showBriefNotice(context, zh ? '已切换运行位置' : 'Runtime location switched');
    } catch (_) {
      if (!context.mounted) return;
      Navigator.of(context, rootNavigator: true).pop();
      showBriefNotice(context, zh ? '切换失败，请查看引擎日志' : 'Switch failed; see the engine log');
    }
  }

  Future<String?> _nameDialog(
    BuildContext context, {
    required String title,
    required String initial,
    required String confirm,
  }) async {
    final controller = TextEditingController(text: initial);
    final result = await showDialog<String>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(title),
        content: TextField(
          controller: controller,
          autofocus: true,
          maxLength: 32,
          decoration: const InputDecoration(hintText: 'Droidspaces'),
          onSubmitted: (value) => Navigator.pop(context, value),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.pop(context), child: const Text('取消')),
          FilledButton(onPressed: () => Navigator.pop(context, controller.text), child: Text(confirm)),
        ],
      ),
    );
    controller.dispose();
    return result?.trim().isEmpty == true ? null : result?.trim();
  }
}

class _Choice {
  const _Choice(this.kind, {this.profile});
  final String kind;
  final DroidspacesProfile? profile;
}
