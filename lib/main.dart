import 'package:flutter/material.dart';

import 'hid/mouse_hid_service.dart';
import 'ui/mouse_home_page.dart';

void main() {
  runApp(const MobileMouseApp());
}

class MobileMouseApp extends StatelessWidget {
  const MobileMouseApp({super.key, this.hidService});

  final MouseHidService? hidService;

  @override
  Widget build(BuildContext context) {
    final colorScheme = ColorScheme.fromSeed(
      seedColor: const Color(0xFF126B5B),
      brightness: Brightness.light,
    );

    return MaterialApp(
      title: '手机触摸板',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: colorScheme,
        useMaterial3: true,
        scaffoldBackgroundColor: const Color(0xFFF3F6F4),
        textTheme: ThemeData.light().textTheme.apply(
          bodyColor: const Color(0xFF17211E),
          displayColor: const Color(0xFF17211E),
        ),
      ),
      home: MouseHomePage(
        service: hidService ?? createDefaultMouseHidService(),
      ),
    );
  }
}
