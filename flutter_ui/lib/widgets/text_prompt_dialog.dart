// SPDX-License-Identifier: GPL-2.0-or-later
import 'package:flutter/material.dart';

import '../l10n/app_l10n.dart';

class ObsTextPromptDialog extends StatefulWidget {
  final String title;
  final String labelText;
  final String initialValue;
  final String confirmLabel;

  const ObsTextPromptDialog({
    super.key,
    required this.title,
    required this.labelText,
    required this.initialValue,
    required this.confirmLabel,
  });

  @override
  State<ObsTextPromptDialog> createState() => ObsTextPromptDialogState();
}

class ObsTextPromptDialogState extends State<ObsTextPromptDialog> {
  late final TextEditingController _ctrl;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.initialValue);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  void _submit() {
    final value = _ctrl.text.trim();
    if (value.isNotEmpty) Navigator.pop(context, value);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      scrollable: true,
      insetPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 12),
      title: Text(
        widget.title,
        style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w800),
      ),
      content: TextField(
        controller: _ctrl,
        autofocus: true,
        textInputAction: TextInputAction.done,
        onSubmitted: (_) => _submit(),
        decoration: InputDecoration(labelText: widget.labelText),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: Text(tr('Cancelar')),
        ),
        FilledButton(onPressed: _submit, child: Text(widget.confirmLabel)),
      ],
    );
  }
}
