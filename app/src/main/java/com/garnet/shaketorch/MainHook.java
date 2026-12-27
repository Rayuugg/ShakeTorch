package com.garnet.shaketorch;

import android.app.Application;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    // 摇晃触发阈值 (m/s^2)
    private static final float SHAKE_THRESHOLD = 16.5f;
    // 连续两次峰值之间的最大间隔 (毫秒)
    private static final long SHAKE_INTERVAL_MS = 450L;
    // 触发后的冷却时间 (毫秒)
    private static final long COOLDOWN_MS = 1500L;

    private boolean isInitialized = false;
    private boolean isTorchOn = false;
    private volatile boolean isPocketCovered = false; // 距离传感器防口袋遮挡标志
    private long lastShakePeakTime = 0L;
    private long lastToggleTime = 0L;
    private String backCameraId = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.systemui".equals(lpparam.packageName)) {
            return;
        }

        XposedHelpers.findAndHookMethod(
                Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (isInitialized) return;
                        Context context = (Context) param.thisObject;
                        initShakeListener(context);
                        isInitialized = true;
                    }
                }
        );
    }

    private void initShakeListener(Context context) {
        try {
            SensorManager sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);

            if (sensorManager == null || cameraManager == null) return;

            // 1. 查找后置带闪光灯的摄像头 ID
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lensFacing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && lensFacing != null
                        && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                    backCameraId = id;
                    break;
                }
            }

            if (backCameraId == null) return;

            // 2. 监听系统手电筒状态变化
            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (backCameraId.equals(cameraId)) {
                        isTorchOn = enabled;
                    }
                }
            }, null);

            // 3. 注册距离传感器 (防口袋误触核心)
            Sensor proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            if (proximitySensor != null) {
                final float maxRange = proximitySensor.getMaximumRange();
                sensorManager.registerListener(new SensorEventListener() {
                    @Override
                    public void onSensorChanged(SensorEvent event) {
                        float distance = event.values[0];
                        // 距离小于最大量程（通常为 0cm 或 < 5cm）判定为被口袋/物体遮挡
                        isPocketCovered = (distance < maxRange && distance < 5.0f);
                    }

                    @Override
                    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
                }, proximitySensor, SensorManager.SENSOR_DELAY_NORMAL);
            }

            // 4. 注册加速度传感器 (在 SystemUI 进程中即便熄屏，只要触发硬件中断或持锁即可保持感知)
            Sensor linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
            if (linearAccel == null) {
                linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }

            final boolean isRawAccel = (linearAccel.getType() == Sensor.TYPE_ACCELEROMETER);

            sensorManager.registerListener(new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    long now = System.currentTimeMillis();
                    if (now - lastToggleTime < COOLDOWN_MS) {
                        return;
                    }

                    // 防口袋误触：如果屏幕处于熄灭状态，且距离传感器被遮挡，拒绝开启手电筒
                    // (若此时手电筒已经是亮着的，则允许在任何状态下摇晃关闭，方便盲操)
                    boolean isScreenOff = (powerManager != null && !powerManager.isInteractive());
                    if (isScreenOff && isPocketCovered && !isTorchOn) {
                        return;
                    }

                    float x = event.values[0];
                    float y = event.values[1];
                    float z = event.values[2];

                    double acceleration = Math.sqrt(x * x + y * y + z * z);
                    if (isRawAccel) {
                        acceleration = Math.abs(acceleration - SensorManager.GRAVITY_EARTH);
                    }

                    if (acceleration > SHAKE_THRESHOLD) {
                        if (now - lastShakePeakTime < SHAKE_INTERVAL_MS && now - lastShakePeakTime > 80L) {
                            lastToggleTime = now;
                            lastShakePeakTime = 0L;
                            toggleTorch(context, cameraManager);
                        } else {
                            lastShakePeakTime = now;
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            }, linearAccel, SensorManager.SENSOR_DELAY_GAME);

            XposedBridge.log("ShakeTorch: 熄屏摇晃+防口袋误触监听已启动");
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 初始化失败: " + t.getMessage());
        }
    }

    private void toggleTorch(Context context, CameraManager cameraManager) {
        try {
            boolean targetState = !isTorchOn;
            cameraManager.setTorchMode(backCameraId, targetState);
            isTorchOn = targetState;
            vibrateFeedback(context);
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 切换失败: " + t.getMessage());
        }
    }

    private void vibrateFeedback(Context context) {
        try {
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable ignored) {}
    }
}
