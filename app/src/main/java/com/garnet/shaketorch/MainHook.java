package com.garnet.shaketorch;

import android.app.Application;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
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

    // 侧边左右（X轴）摇晃波峰阈值（8.0f 轻晃省力且灵敏）
    private static final float LATERAL_PEAK_THRESHOLD = 8.0f;
    // 回落低谷阈值（放宽至 5.0f，避免 20ms 采样率下漏检回落点）
    private static final float LATERAL_VALLEY_THRESHOLD = 5.0f;
    // 需要累计的交替方向波峰次数：3 次 = 明确摇两下（左-右-左，剔除单次挥动的 2 个波峰）
    private static final int REQUIRED_PEAK_COUNT = 3;
    // 完成整套“摇两下”动作的最大总耗时（1100ms）
    private static final long MAX_SHAKE_DURATION_MS = 1100L;
    // 触发后的冷却时间（毫秒）
    private static final long COOLDOWN_MS = 1000L;
    // 检测到拿起/移动后的短暂唤醒时长（毫秒）
    private static final long WAKE_WINDOW_MS = 3500L;

    private int peakCount = 0;
    private int lastPeakDirection = 0;
    private boolean readyForNextPeak = true;
    private long firstPeakTime = 0L;

    private boolean isInitialized = false;
    private volatile boolean isTorchOn = false;
    private volatile boolean isPocketCovered = false;
    private long lastToggleTime = 0L;
    private String backCameraId = null;

    private PowerManager.WakeLock motionWakeLock = null;
    private TriggerEventListener significantMotionListener = null;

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
                        final Context context = (Context) param.thisObject;
                        initShakeListener(context);
                        isInitialized = true;
                    }
                }
        );
    }

    private void initShakeListener(final Context context) {
        try {
            final SensorManager sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            final CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            final PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);

            if (sensorManager == null || cameraManager == null) return;

            if (powerManager != null) {
                motionWakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "ShakeTorch:MotionWakeLock"
                );
                motionWakeLock.setReferenceCounted(false);
            }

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

            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (backCameraId.equals(cameraId)) {
                        isTorchOn = enabled;
                        updateWakeLockForTorchState(enabled);
                    }
                }
            }, null);

            final Sensor proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            if (proximitySensor != null) {
                final float maxRange = proximitySensor.getMaximumRange();
                sensorManager.registerListener(new SensorEventListener() {
                    @Override
                    public void onSensorChanged(SensorEvent event) {
                        float distance = event.values[0];
                        isPocketCovered = (distance < maxRange && distance < 5.0f);
                    }

                    @Override
                    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
                }, proximitySensor, SensorManager.SENSOR_DELAY_NORMAL);
            }

            final Sensor sigMotionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
            if (sigMotionSensor != null) {
                significantMotionListener = new TriggerEventListener() {
                    @Override
                    public void onTrigger(TriggerEvent event) {
                        if (motionWakeLock != null && !isTorchOn) {
                            try {
                                motionWakeLock.acquire(WAKE_WINDOW_MS);
                            } catch (Throwable ignored) {}
                        }
                        sensorManager.requestTriggerSensor(this, sigMotionSensor);
                    }
                };
                sensorManager.requestTriggerSensor(significantMotionListener, sigMotionSensor);
            }

            Sensor linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
            final boolean hasLinearAccel = (linearAccel != null);
            if (!hasLinearAccel) {
                linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }

            sensorManager.registerListener(new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    long now = System.currentTimeMillis();
                    if (now - lastToggleTime < COOLDOWN_MS) {
                        return;
                    }

                    boolean isScreenOff = (powerManager != null && !powerManager.isInteractive());
                    if (!isTorchOn && isScreenOff && isPocketCovered) {
                        resetShakeState();
                        return;
                    }

                    float rawX = event.values[0];
                    float absX = Math.abs(rawX);

                    if (!hasLinearAccel) {
                        float z = Math.abs(event.values[2]);
                        if (absX <= z) {
                            absX = 0f;
                        }
                    }

                    if (peakCount > 0 && (now - firstPeakTime > MAX_SHAKE_DURATION_MS)) {
                        resetShakeState();
                    }

                    if (!readyForNextPeak && absX < LATERAL_VALLEY_THRESHOLD) {
                        readyForNextPeak = true;
                    }

                    if (readyForNextPeak && absX > LATERAL_PEAK_THRESHOLD) {
                        int currentDirection = (rawX > 0) ? 1 : -1;

                        if (peakCount == 0 || currentDirection != lastPeakDirection) {
                            if (peakCount == 0) {
                                firstPeakTime = now;
                            }
                            peakCount++;
                            lastPeakDirection = currentDirection;
                            readyForNextPeak = false;

                            if (peakCount >= REQUIRED_PEAK_COUNT) {
                                resetShakeState();
                                lastToggleTime = now;
                                toggleTorch(context, cameraManager);
                            }
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            }, linearAccel, SensorManager.SENSOR_DELAY_GAME);

            XposedBridge.log("ShakeTorch: 侧边摇两下(3交替波峰)手电筒已启动");
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 初始化失败: " + t.getMessage());
        }
    }

    private void resetShakeState() {
        peakCount = 0;
        lastPeakDirection = 0;
        readyForNextPeak = true;
    }

    private void toggleTorch(Context context, CameraManager cameraManager) {
        try {
            boolean targetState = !isTorchOn;
            cameraManager.setTorchMode(backCameraId, targetState);
            isTorchOn = targetState;
            updateWakeLockForTorchState(targetState);
            vibrateFeedback(context);
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 切换失败: " + t.getMessage());
        }
    }

    private void updateWakeLockForTorchState(boolean torchEnabled) {
        if (motionWakeLock == null) return;
        try {
            if (torchEnabled) {
                motionWakeLock.acquire(15 * 60 * 1000L);
            } else if (motionWakeLock.isHeld()) {
                motionWakeLock.release();
            }
        } catch (Throwable ignored) {}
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
