package com.prorun.treadmill705;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@CapacitorPlugin(
        name = "ProFormBle",
        permissions = {
                @Permission(
                        alias = "bleScan",
                        strings = { Manifest.permission.BLUETOOTH_SCAN }
                ),
                @Permission(
                        alias = "bleConnect",
                        strings = { Manifest.permission.BLUETOOTH_CONNECT }
                ),
                @Permission(
                        alias = "location",
                        strings = { Manifest.permission.ACCESS_FINE_LOCATION }
                ),
                @Permission(
                        alias = "notifications",
                        strings = { Manifest.permission.POST_NOTIFICATIONS }
                )
        }
)
public class ProFormBlePlugin extends Plugin {
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic notifyChar;
    private BluetoothLeScanner activeScanner;
    private ScanCallback activeScanCallback;

    private PluginCall pendingConnectCall;
    private PluginCall pendingWriteCall;
    private Runnable writeTimeoutRunnable;
    private Runnable scanTimeoutRunnable;

    private UUID targetServiceUuid;
    private UUID targetWriteUuid;
    private UUID targetNotifyUuid;
    private boolean wideScanMode = false;
    private boolean isConnected = false;

    private final Map<String, BluetoothDevice> foundDevices = new LinkedHashMap<>();
    private final Map<String, Integer> foundRssi = new LinkedHashMap<>();

    @PluginMethod
    public void scanAndConnect(PluginCall call) {
        if (pendingConnectCall != null) {
            pendingConnectCall.reject("Ya hay una conexión en curso.");
            pendingConnectCall = null;
        }

        String svc = call.getString("serviceUuid", "00001533-1412-efde-1523-785feabcd123");
        String wr = call.getString("writeUuid", "00001534-1412-efde-1523-785feabcd123");
        String nt = call.getString("notifyUuid", "00001535-1412-efde-1523-785feabcd123");
        targetServiceUuid = UUID.fromString(svc);
        targetWriteUuid = UUID.fromString(wr);
        targetNotifyUuid = UUID.fromString(nt);
        wideScanMode = Boolean.TRUE.equals(call.getBoolean("wideScan", false));

        if (!hasRequiredBlePermissions()) {
            pendingConnectCall = call;
            List<String> aliases = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                aliases.add("bleScan");
                aliases.add("bleConnect");
            } else {
                aliases.add("location");
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                aliases.add("notifications");
            }
            requestPermissionForAliases(aliases.toArray(new String[0]), call, "blePermissionsCallback");
            return;
        }

        startScanFlow(call);
    }

    @PermissionCallback
    private void blePermissionsCallback(PluginCall call) {
        if (hasRequiredBlePermissions()) {
            startScanFlow(call);
        } else {
            pendingConnectCall = null;
            call.reject("Permisos de Bluetooth necesarios para conectar con la ProForm 705 CST.");
        }
    }

    private boolean hasRequiredBlePermissions() {
        Context ctx = getContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                    && ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private void startScanFlow(PluginCall call) {
        cleanupGattOnly();

        BluetoothManager manager = (BluetoothManager) getContext().getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = manager != null ? manager.getAdapter() : null;
        if (adapter == null) {
            call.reject("Este dispositivo no tiene Bluetooth.");
            return;
        }
        if (!adapter.isEnabled()) {
            try {
                Intent enableBt = new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE);
                Activity act = getActivity();
                if (act != null) {
                    act.startActivity(enableBt);
                }
            } catch (Exception ignored) {
            }
            call.reject("Activa el Bluetooth en tu móvil y vuelve a intentarlo.");
            return;
        }

        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            call.reject("No se pudo iniciar el escáner Bluetooth LE.");
            return;
        }

        pendingConnectCall = call;
        foundDevices.clear();
        foundRssi.clear();
        activeScanner = scanner;

        activeScanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                if (device == null) return;
                String address = device.getAddress();
                if (address == null) return;

                String name = safeDeviceName(device);
                boolean hasSvc = false;
                if (result.getScanRecord() != null && result.getScanRecord().getServiceUuids() != null) {
                    for (ParcelUuid pu : result.getScanRecord().getServiceUuids()) {
                        if (pu != null && targetServiceUuid.equals(pu.getUuid())) {
                            hasSvc = true;
                            break;
                        }
                    }
                }

                boolean matchesName = false;
                if (name != null) {
                    String upper = name.toUpperCase(Locale.ROOT);
                    matchesName = upper.startsWith("I_TL")
                            || upper.contains("PROFORM")
                            || upper.contains("NORDICTRACK");
                }

                if (wideScanMode) {
                    if (name == null || name.isEmpty()) {
                        if (!hasSvc) return;
                    }
                } else {
                    if (!hasSvc && !matchesName) return;
                }

                foundDevices.put(address, device);
                foundRssi.put(address, result.getRssi());

                // Conexión inmediata cuando aparece una coincidencia exacta en modo normal
                if (!wideScanMode && (hasSvc || matchesName)) {
                    stopScanning();
                    connectToDevice(device);
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                stopScanning();
                rejectPendingConnect("Error al escanear Bluetooth (código " + errorCode + ").");
            }
        };

        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, activeScanCallback);
        } catch (Exception e) {
            stopScanning();
            rejectPendingConnect("No se pudo iniciar escaneo BLE: " + e.getMessage());
            return;
        }

        scanTimeoutRunnable = () -> {
            stopScanning();
            if (pendingConnectCall == null) return;
            if (foundDevices.isEmpty()) {
                rejectPendingConnect("No se encontró la ProForm 705 CST. Asegúrate de que la cinta esté encendida.");
                return;
            }
            if (foundDevices.size() == 1) {
                BluetoothDevice only = foundDevices.values().iterator().next();
                connectToDevice(only);
                return;
            }
            showDeviceChooser();
        };
        mainHandler.postDelayed(scanTimeoutRunnable, wideScanMode ? 6000 : 10000);
    }

    @SuppressLint("MissingPermission")
    private void stopScanning() {
        if (scanTimeoutRunnable != null) {
            mainHandler.removeCallbacks(scanTimeoutRunnable);
            scanTimeoutRunnable = null;
        }
        if (activeScanner != null && activeScanCallback != null) {
            try {
                activeScanner.stopScan(activeScanCallback);
            } catch (Exception ignored) {
            }
        }
        activeScanner = null;
        activeScanCallback = null;
    }

    @SuppressLint("MissingPermission")
    private void showDeviceChooser() {
        Activity activity = getActivity();
        if (activity == null) {
            rejectPendingConnect("No se pudo mostrar la lista de dispositivos.");
            return;
        }
        List<BluetoothDevice> list = new ArrayList<>(foundDevices.values());
        String[] labels = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            BluetoothDevice d = list.get(i);
            String name = safeDeviceName(d);
            Integer rssi = foundRssi.get(d.getAddress());
            labels[i] = (name != null && !name.isEmpty() ? name : "Dispositivo BLE")
                    + " (" + d.getAddress() + (rssi != null ? ", " + rssi + " dBm" : "") + ")";
        }

        activity.runOnUiThread(() -> {
            new AlertDialog.Builder(activity)
                    .setTitle("Selecciona tu cinta ProForm")
                    .setItems(labels, (dialog, which) -> connectToDevice(list.get(which)))
                    .setNegativeButton("Cancelar", (dialog, which) -> rejectPendingConnect("Selección cancelada."))
                    .setOnCancelListener(dialog -> rejectPendingConnect("Selección cancelada."))
                    .show();
        });
    }

    @SuppressLint("MissingPermission")
    private void connectToDevice(BluetoothDevice device) {
        ProFormBleService.startService(
                getContext(),
                "ProRun 705 · Conectando...",
                "Enlazando con " + (safeDeviceName(device) != null ? safeDeviceName(device) : "ProForm 705 CST")
        );

        BluetoothGattCallback callback = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    isConnected = true;
                    mainHandler.postDelayed(() -> {
                        try {
                            gatt.discoverServices();
                        } catch (Exception e) {
                            rejectPendingConnect("Error descubriendo servicios GATT: " + e.getMessage());
                        }
                    }, 300);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    boolean wasReady = isConnected;
                    isConnected = false;
                    resolveWriteFailure("Conexión Bluetooth cerrada.");
                    cleanupGattOnly();
                    ProFormBleService.stopService(getContext());
                    if (pendingConnectCall != null) {
                        rejectPendingConnect("No se pudo conectar con la cinta (estado " + status + ").");
                    } else if (wasReady) {
                        JSObject data = new JSObject();
                        data.put("status", status);
                        notifyListeners("disconnected", data);
                    }
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    rejectPendingConnect("Error leyendo servicios Bluetooth (estado " + status + ").");
                    return;
                }
                BluetoothGattService svc = gatt.getService(targetServiceUuid);
                if (svc == null) {
                    rejectPendingConnect("La cinta no expone el servicio ProForm 0x1533.");
                    return;
                }
                writeChar = svc.getCharacteristic(targetWriteUuid);
                notifyChar = svc.getCharacteristic(targetNotifyUuid);
                if (writeChar == null || notifyChar == null) {
                    rejectPendingConnect("No se encontraron las características 0x1534 / 0x1535.");
                    return;
                }

                boolean localOk = gatt.setCharacteristicNotification(notifyChar, true);
                if (!localOk) {
                    rejectPendingConnect("No se pudo activar la notificación local.");
                    return;
                }

                BluetoothGattDescriptor cccd = notifyChar.getDescriptor(CCCD_UUID);
                if (cccd != null) {
                    boolean descOk;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        int res = gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        descOk = (res == BluetoothGatt.GATT_SUCCESS);
                    } else {
                        cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        descOk = gatt.writeDescriptor(cccd);
                    }
                    if (!descOk) {
                        resolveConnectSuccess(device);
                    }
                } else {
                    resolveConnectSuccess(device);
                }
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                if (CCCD_UUID.equals(descriptor.getUuid())) {
                    resolveConnectSuccess(device);
                }
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, byte[] value) {
                emitNotification(characteristic.getUuid(), value);
            }

            @Override
            @Deprecated
            public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    emitNotification(characteristic.getUuid(), characteristic.getValue());
                }
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
                if (writeTimeoutRunnable != null) {
                    mainHandler.removeCallbacks(writeTimeoutRunnable);
                    writeTimeoutRunnable = null;
                }
                PluginCall wCall = pendingWriteCall;
                pendingWriteCall = null;
                if (wCall != null) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        JSObject out = new JSObject();
                        out.put("ok", true);
                        wCall.resolve(out);
                    } else {
                        wCall.reject("Fallo de escritura BLE (estado " + status + ")");
                    }
                }
            }
        };

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bluetoothGatt = device.connectGatt(getContext(), false, callback, BluetoothDevice.TRANSPORT_LE);
            } else {
                bluetoothGatt = device.connectGatt(getContext(), false, callback);
            }
        } catch (Exception e) {
            ProFormBleService.stopService(getContext());
            rejectPendingConnect("Error conectando GATT: " + e.getMessage());
        }
    }

    private void emitNotification(UUID charUuid, byte[] value) {
        if (value == null || value.length == 0 || !targetNotifyUuid.equals(charUuid)) {
            return;
        }
        JSObject data = new JSObject();
        data.put("hex", bytesToHex(value));
        notifyListeners("notification", data);
    }

    @SuppressLint("MissingPermission")
    private void resolveConnectSuccess(BluetoothDevice device) {
        if (pendingConnectCall == null) return;
        PluginCall call = pendingConnectCall;
        pendingConnectCall = null;
        String name = safeDeviceName(device);
        String finalName = (name != null && !name.isEmpty()) ? name : "ProForm 705 CST";

        ProFormBleService.updateNotificationText(
                getContext(),
                "ProRun 705 · Conectado",
                finalName + " listo en segundo plano"
        );

        JSObject out = new JSObject();
        out.put("name", finalName);
        out.put("address", device.getAddress());
        call.resolve(out);
    }

    private void rejectPendingConnect(String message) {
        stopScanning();
        cleanupGattOnly();
        ProFormBleService.stopService(getContext());
        if (pendingConnectCall != null) {
            PluginCall call = pendingConnectCall;
            pendingConnectCall = null;
            call.reject(message);
        }
    }

    @PluginMethod
    @SuppressLint("MissingPermission")
    public void writeBytes(PluginCall call) {
        if (bluetoothGatt == null || writeChar == null || !isConnected) {
            call.reject("Cinta ProForm no conectada.");
            return;
        }
        String hex = call.getString("hex", "");
        byte[] payload = hexToBytes(hex);
        if (payload.length == 0) {
            call.reject("Trama vacía.");
            return;
        }
        if (pendingWriteCall != null) {
            resolveWriteFailure("Escritura reemplazada por una nueva.");
        }

        pendingWriteCall = call;
        writeTimeoutRunnable = () -> {
            PluginCall wCall = pendingWriteCall;
            pendingWriteCall = null;
            if (wCall != null) {
                JSObject out = new JSObject();
                out.put("ok", true);
                out.put("timeout", true);
                wCall.resolve(out);
            }
        };
        mainHandler.postDelayed(writeTimeoutRunnable, 1200);

        boolean started;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int res = bluetoothGatt.writeCharacteristic(
                        writeChar,
                        payload,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                );
                started = (res == BluetoothGatt.GATT_SUCCESS);
            } else {
                writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                writeChar.setValue(payload);
                started = bluetoothGatt.writeCharacteristic(writeChar);
            }
        } catch (Exception e) {
            resolveWriteFailure("Excepción TX BLE: " + e.getMessage());
            return;
        }

        if (!started) {
            resolveWriteFailure("Android rechazó iniciar la escritura BLE.");
        }
    }

    private void resolveWriteFailure(String message) {
        if (writeTimeoutRunnable != null) {
            mainHandler.removeCallbacks(writeTimeoutRunnable);
            writeTimeoutRunnable = null;
        }
        if (pendingWriteCall != null) {
            PluginCall wCall = pendingWriteCall;
            pendingWriteCall = null;
            wCall.reject(message);
        }
    }

    @PluginMethod
    public void updateNotification(PluginCall call) {
        String title = call.getString("title", "ProRun 705");
        String text = call.getString("text", "Bluetooth activo");
        ProFormBleService.updateNotificationText(getContext(), title, text);
        JSObject out = new JSObject();
        out.put("ok", true);
        call.resolve(out);
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        isConnected = false;
        stopScanning();
        resolveWriteFailure("Desconectado por el usuario.");
        cleanupGattOnly();
        ProFormBleService.stopService(getContext());
        JSObject out = new JSObject();
        out.put("ok", true);
        call.resolve(out);
    }

    @SuppressLint("MissingPermission")
    private void cleanupGattOnly() {
        writeChar = null;
        notifyChar = null;
        if (bluetoothGatt != null) {
            try {
                bluetoothGatt.disconnect();
            } catch (Exception ignored) {
            }
            try {
                bluetoothGatt.close();
            } catch (Exception ignored) {
            }
            bluetoothGatt = null;
        }
    }

    @SuppressLint("MissingPermission")
    private String safeDeviceName(BluetoothDevice device) {
        try {
            return device.getName();
        } catch (Exception e) {
            return null;
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hexArray = "0123456789abcdef".toCharArray();
        char[] hexChars = new char[bytes.length * 2];
        for (int j = 0; j < bytes.length; j++) {
            int v = bytes[j] & 0xFF;
            hexChars[j * 2] = hexArray[v >>> 4];
            hexChars[j * 2 + 1] = hexArray[v & 0x0F];
        }
        return new String(hexChars);
    }

    private static byte[] hexToBytes(String hex) {
        String clean = hex.replaceAll("\\s+", "");
        int len = clean.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len - 1; i += 2) {
            data[i / 2] = (byte) ((Character.digit(clean.charAt(i), 16) << 4)
                    + Character.digit(clean.charAt(i + 1), 16));
        }
        return data;
    }

    @Override
    protected void handleOnDestroy() {
        stopScanning();
        cleanupGattOnly();
        ProFormBleService.stopService(getContext());
        super.handleOnDestroy();
    }
}
