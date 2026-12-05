import React, { useEffect, useState } from 'react';
import { View, Text, StyleSheet, ToastAndroid } from 'react-native';
import SettingsSection from './SettingsSection';
import SettingsInput from './SettingsInput';
import SettingsSwitch from './SettingsSwitch';
import SettingsButton from './SettingsButton';
import SettingsInfoBox from './SettingsInfoBox';
import ClientCertModule, { ClientCertStatus } from '../../utils/ClientCertModule';

/**
 * ClientCertSection — imports and manages the mTLS client certificate (.p12) the WebView
 * presents to mTLS-gated sites (e.g. acomfence.shop), so the site loads with no OS chooser.
 *
 * Self-contained: loads/persists via the native ClientCertModule (EncryptedSharedPreferences).
 * The .p12 password never leaves the device. Distinct from the upstream server-SSL-trust UI.
 */
const ClientCertSection: React.FC = () => {
  const [status, setStatus] = useState<ClientCertStatus | null>(null);
  const [password, setPassword] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    let mounted = true;
    ClientCertModule.getStatus()
      .then((s) => {
        if (mounted) setStatus(s);
      })
      .catch(() => {
        /* module not available yet — leave status null */
      });
    return () => {
      mounted = false;
    };
  }, []);

  const importCert = async (): Promise<void> => {
    setError('');
    setBusy(true);
    try {
      const s = await ClientCertModule.pickAndImportP12(password);
      setStatus(s);
      setPassword('');
      ToastAndroid.show('Client certificate imported', ToastAndroid.SHORT);
    } catch (e: any) {
      if (e?.code !== 'CANCELLED') {
        setError(e?.message || 'Import failed');
      }
    } finally {
      setBusy(false);
    }
  };

  const toggleEnabled = async (value: boolean): Promise<void> => {
    try {
      const s = await ClientCertModule.setEnabled(value);
      setStatus(s);
    } catch (e: any) {
      setError(e?.message || 'Could not update setting');
    }
  };

  const removeCert = async (): Promise<void> => {
    try {
      await ClientCertModule.clearClientCert();
      const s = await ClientCertModule.getStatus();
      setStatus(s);
      ToastAndroid.show('Client certificate removed', ToastAndroid.SHORT);
    } catch (e: any) {
      setError(e?.message || 'Could not remove certificate');
    }
  };

  const expiry = status?.notAfter
    ? new Date(status.notAfter).toLocaleDateString()
    : null;

  return (
    <SettingsSection title="Client Certificate (mTLS)" icon="certificate">
      <SettingsInfoBox variant="info">
        <Text>
          Import a client certificate (.p12/.pfx) so this device can open sites that require
          mutual TLS — without any certificate-picker dialog. The file and its password are
          stored encrypted on this device only.
        </Text>
      </SettingsInfoBox>

      {status?.hasCert ? (
        <View style={styles.statusBox}>
          <Text style={styles.statusLine}>Installed: {status.subject || 'certificate'}</Text>
          {status.issuer ? (
            <Text style={styles.statusSub}>Issuer: {status.issuer}</Text>
          ) : null}
          {expiry ? <Text style={styles.statusSub}>Expires: {expiry}</Text> : null}
        </View>
      ) : (
        <Text style={styles.statusSub}>No client certificate installed.</Text>
      )}

      <SettingsInput
        label="Certificate password"
        value={password}
        onChangeText={setPassword}
        placeholder="Password for the .p12 file"
        secureTextEntry
        autoCapitalize="none"
        error={error || undefined}
      />

      <SettingsButton
        title={status?.hasCert ? 'Replace certificate…' : 'Import .p12…'}
        icon="upload"
        onPress={importCert}
        loading={busy}
        variant="primary"
      />

      {status?.hasCert ? (
        <>
          <SettingsSwitch
            label="Use for mutual TLS"
            hint="Present this certificate when a site requests one"
            value={status.enabled}
            onValueChange={toggleEnabled}
          />
          <SettingsButton
            title="Remove certificate"
            icon="delete"
            onPress={removeCert}
            variant="danger"
          />
        </>
      ) : null}
    </SettingsSection>
  );
};

const styles = StyleSheet.create({
  statusBox: { paddingVertical: 8 },
  statusLine: { fontSize: 14, fontWeight: '600' },
  statusSub: { fontSize: 13, opacity: 0.7, marginTop: 2 },
});

export default ClientCertSection;
