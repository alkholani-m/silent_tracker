import 'package:flutter/material.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  runApp(const SilentTrackerApp());
}

class SilentTrackerApp extends StatelessWidget {
  const SilentTrackerApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      debugShowCheckedModeBanner: false,
      theme: ThemeData.dark().copyWith(
        scaffoldBackgroundColor: const Color(0xFF0F172A),
        colorScheme: const ColorScheme.dark(
          primary: Color(0xFFD4AF37),
          surface: Color(0xFF1E293B),
        ),
      ),
      home: const Directionality(
        textDirection: TextDirection.rtl,
        child: ControlPanelScreen(),
      ),
    );
  }
}

class ControlPanelScreen extends StatefulWidget {
  const ControlPanelScreen({super.key});

  @override
  State<ControlPanelScreen> createState() => _ControlPanelScreenState();
}

class _ControlPanelScreenState extends State<ControlPanelScreen> {
  final _secretWordController = TextEditingController(text: 'وينك');
  final _trustedNumberController = TextEditingController();
  final _ussdTemplateController = TextEditingController(text: '*123*{NUMBER}#');

  bool _smsGranted = false;
  bool _locationGranted = false;
  bool _phoneGranted = false;
  bool _batteryIgnored = false;

  @override
  void initState() {
    super.initState();
    _loadSettings();
    _checkPermissions();
  }

  Future<void> _loadSettings() async {
    final prefs = await SharedPreferences.getInstance();
    setState(() {
      _secretWordController.text = prefs.getString('secret_word') ?? 'وينك';
      _trustedNumberController.text = prefs.getString('trusted_number') ?? '';
      _ussdTemplateController.text = prefs.getString('ussd_template') ?? '*123*{NUMBER}#';
    });
  }

  Future<void> _saveSettings() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString('secret_word', _secretWordController.text.trim());
    await prefs.setString('trusted_number', _trustedNumberController.text.trim());
    await prefs.setString('ussd_template', _ussdTemplateController.text.trim());

    if (mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('تم حفظ الإعدادات بنجاح')),
      );
    }
  }

  Future<void> _checkPermissions() async {
    final sms = await Permission.sms.isGranted;
    final loc = await Permission.locationAlways.isGranted;
    final phone = await Permission.phone.isGranted;
    final bat = await Permission.ignoreBatteryOptimizations.isGranted;

    setState(() {
      _smsGranted = sms;
      _locationGranted = loc;
      _phoneGranted = phone;
      _batteryIgnored = bat;
    });
  }

  Future<void> _requestAllPermissions() async {
    await [
      Permission.sms,
      Permission.location,
      Permission.phone,
      Permission.notification,
    ].request();

    await Permission.locationAlways.request();
    await Permission.ignoreBatteryOptimizations.request();
    await _checkPermissions();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('لوحة التحكم والحماية'),
        backgroundColor: const Color(0xFF1E293B),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          _buildSectionTitle('1. حالة الصلاحيات الحرجة'),
          const SizedBox(height: 8),
          _buildPermTile('صلاحية الرسائل (استقبال وإرسال SMS)', _smsGranted),
          _buildPermTile('الموقع الدقيق في الخلفية (طوال الوقت)', _locationGranted),
          _buildPermTile('إجراء مكالمات USSD (خدمة كلمني)', _phoneGranted),
          _buildPermTile('استثناء من توفير البطارية', _batteryIgnored),
          const SizedBox(height: 12),
          ElevatedButton.icon(
            onPressed: _requestAllPermissions,
            icon: const Icon(Icons.security),
            label: const Text('منح جميع الصلاحيات المطلوبة'),
            style: ElevatedButton.styleFrom(
              backgroundColor: const Color(0xFFD4AF37),
              foregroundColor: Colors.black,
              padding: const EdgeInsets.symmetric(vertical: 14),
            ),
          ),
          const Divider(height: 36),
          _buildSectionTitle('2. إعدادات الاستجابة التلقائية'),
          const SizedBox(height: 12),
          TextField(
            controller: _secretWordController,
            decoration: const InputDecoration(
              labelText: 'الكلمة السرية للاستغاثة',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 12),
          TextField(
            controller: _trustedNumberController,
            keyboardType: TextInputType.phone,
            decoration: const InputDecoration(
              labelText: 'رقم هاتفك الثاني الموثوق (اتركه فارغاً لأي رقم)',
              hintText: '77XXXXXXX',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 12),
          TextField(
            controller: _ussdTemplateController,
            decoration: const InputDecoration(
              labelText: 'صيغة كود USSD (كلمني) عند نفاد الرصيد',
              hintText: '*123*{NUMBER}#',
              border: OutlineInputBorder(),
            ),
          ),
          const SizedBox(height: 16),
          ElevatedButton.icon(
            onPressed: _saveSettings,
            icon: const Icon(Icons.save),
            label: const Text('حفظ الإعدادات'),
            style: ElevatedButton.styleFrom(
              padding: const EdgeInsets.symmetric(vertical: 14),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildSectionTitle(String title) {
    return Text(
      title,
      style: const TextStyle(fontSize: 18, fontWeight: FontWeight.bold, color: Color(0xFFD4AF37)),
    );
  }

  Widget _buildPermTile(String title, bool granted) {
    return ListTile(
      contentPadding: EdgeInsets.zero,
      leading: Icon(
        granted ? Icons.check_circle : Icons.error_outline,
        color: granted ? Colors.greenAccent : Colors.redAccent,
      ),
      title: Text(title, style: const TextStyle(fontSize: 14)),
    );
  }
}