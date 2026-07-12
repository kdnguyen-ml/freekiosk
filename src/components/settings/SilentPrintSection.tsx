import React, { useEffect, useState } from 'react';
import { Text, ToastAndroid } from 'react-native';
import SettingsSection from './SettingsSection';
import SettingsInput from './SettingsInput';
import SettingsSwitch from './SettingsSwitch';
import SettingsButton from './SettingsButton';
import SettingsInfoBox from './SettingsInfoBox';
import { StorageService } from '../../utils/storage';
import IppPrintModule from '../../utils/IppPrintModule';

/**
 * SilentPrintSection — configures the silent, driverless (IPP) printer for unattended kiosks.
 *
 * A page inside the WebView triggers printing via the FreeKiosk bridge (postMessage
 * `silentPrint`); this section supplies the printer address the native IppPrintModule submits to.
 * NEVER uses Android's print dialog. Distinct from the upstream "Printing" (PrintManager) toggle.
 */
const SilentPrintSection: React.FC = () => {
  const [enabled, setEnabled] = useState(false);
  const [address, setAddress] = useState('');
  const [port, setPort] = useState('631');
  const [copies, setCopies] = useState('1');
  const [testing, setTesting] = useState(false);

  useEffect(() => {
    let mounted = true;
    (async () => {
      const [e, a, p, c] = await Promise.all([
        StorageService.getSilentPrintEnabled(),
        StorageService.getSilentPrintAddress(),
        StorageService.getSilentPrintPort(),
        StorageService.getSilentPrintCopies(),
      ]);
      if (!mounted) return;
      setEnabled(e);
      setAddress(a);
      setPort(String(p));
      setCopies(String(c));
    })();
    return () => {
      mounted = false;
    };
  }, []);

  const onToggleEnabled = (value: boolean): void => {
    setEnabled(value);
    StorageService.saveSilentPrintEnabled(value);
  };

  const onChangeAddress = (value: string): void => {
    setAddress(value);
    StorageService.saveSilentPrintAddress(value.trim());
  };

  const onChangePort = (value: string): void => {
    const digits = value.replace(/[^0-9]/g, '');
    setPort(digits);
    const n = parseInt(digits, 10);
    if (Number.isFinite(n) && n > 0 && n <= 65535) {
      StorageService.saveSilentPrintPort(n);
    }
  };

  const onChangeCopies = (value: string): void => {
    const digits = value.replace(/[^0-9]/g, '');
    setCopies(digits);
    const n = parseInt(digits, 10);
    if (Number.isFinite(n) && n > 0) {
      StorageService.saveSilentPrintCopies(n);
    }
  };

  const testPrint = async (): Promise<void> => {
    if (!address.trim()) {
      ToastAndroid.show('Enter a printer address first', ToastAndroid.SHORT);
      return;
    }
    setTesting(true);
    try {
      const p = parseInt(port, 10);
      await IppPrintModule.printTestPage(address.trim(), Number.isFinite(p) && p > 0 ? p : 631);
      ToastAndroid.show('Test page sent to printer', ToastAndroid.LONG);
    } catch (e: any) {
      const code: string = e?.code || 'IPP_ERROR';
      ToastAndroid.show(`Test print failed: ${code.replace(/_/g, ' ').toLowerCase()}`, ToastAndroid.LONG);
    } finally {
      setTesting(false);
    }
  };

  return (
    <SettingsSection title="Silent Printing (IPP)" icon="printer">
      <SettingsInfoBox variant="info">
        <Text>
          Prints PDFs directly to a network printer with no print dialog — for unattended
          kiosks. The page in the WebView triggers printing; this is only the printer address.
          Separate from the "Printing" toggle above (which uses Android's print dialog).
        </Text>
      </SettingsInfoBox>

      <SettingsSwitch
        label="Enable silent printing"
        value={enabled}
        onValueChange={onToggleEnabled}
      />

      {enabled ? (
        <>
          <SettingsInput
            label="Printer address"
            hint="IP address or hostname of an IPP / AirPrint printer"
            value={address}
            onChangeText={onChangeAddress}
            placeholder="e.g. 192.168.1.50"
            autoCapitalize="none"
            keyboardType="default"
          />
          <SettingsInput
            label="Port"
            value={port}
            onChangeText={onChangePort}
            placeholder="631"
            keyboardType="numeric"
            maxLength={5}
          />
          <SettingsInput
            label="Copies"
            value={copies}
            onChangeText={onChangeCopies}
            placeholder="1"
            keyboardType="numeric"
            maxLength={3}
          />
          <SettingsButton
            title="Test Print"
            icon="test-tube"
            onPress={testPrint}
            loading={testing}
            variant="secondary"
          />
        </>
      ) : null}
    </SettingsSection>
  );
};

export default SilentPrintSection;
