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

    // 摇晃波峰触发阈值 (9.2f 轻晃手腕即可达到)
    private static final float SHAKE_PEAK_THRESHOLD = 9.2f;
    // 回落低谷阈值 (加速度降到此值以下，判定第一次甩动已结束，准备接收第二次)
    private static final float SHAKE_VALLEY_THRESHOLD = 4.5f;
    // 整个两次摇晃动作的最大总耗时 (毫秒)
    private static final long MAX_SHAKE_DURATION_MS = 750L;
    // 触发后的冷却时间 (毫秒)
    private static final long COOLDOWN_MS = 1000L;
    // 检测到拿起/移动后的短暂唤醒时长 (毫秒)
    private static final long WAKE_WINDOW_MS = 3500L;

    // 状态机阶段：0=等待第一次波峰，1=已达第一次波峰(等待回落)，2=已回落(等待第二次波峰)
    private int shakeState = 0;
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
            if (linearAccel == null) {
                linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }

            final boolean isRawAccel = (linearAccel.getType() == Sensor.TYPE_ACCELEROMETER);

            // 使用 SENSOR_DELAY_FASTEST 最高采样率，确保不错过任何一次快速轻晃的波峰与低谷
            sensorManager.registerListener(new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    long now = System.currentTimeMillis();
                    if (now - lastToggleTime < COOLDOWN_MS) {
                        return;
                    }

                    boolean isScreenOff = (powerManager != null && !powerManager.isInteractive());
                    if (!isTorchOn && isScreenOff && isPocketCovered) {
                        shakeState = 0;
                        return;
                    }

                    float x = event.values[0];
                    float y = event.values[1];
                    float z = event.values[2];

                    double acceleration = Math.sqrt(x * x + y * y + z * z);
                    if (isRawAccel) {
                        acceleration = Math.abs(acceleration - SensorManager.GRAVITY_EARTH);
                    }

                    // 超时重置状态机（超过 750ms 未完成第二次摇晃则归零）
                    if (shakeState > 0 && (now - firstPeakTime > MAX_SHAKE_DURATION_MS)) {
                        shakeState = 0;
                    }

                    if (shakeState == 0) {
                        if (acceleration > SHAKE_PEAK_THRESHOLD) {
                            shakeState = 1;
                            firstPeakTime = now;
                        }
                    } else if (shakeState == 1) {
                        if (acceleration < SHAKE_VALLEY_THRESHOLD) {
                            shakeState = 2;
                        }
                    } else if (shakeState == 2) {
                        if (acceleration > SHAKE_PEAK_THRESHOLD) {
                            shakeState = 0;
                            lastToggleTime = now;
                            toggleTorch(context, cameraManager);
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            }, linearAccel, SensorManager.SENSOR_DELAY_FASTEST);

            XposedBridge.log("ShakeTorch: 三段式状态机摇晃手电筒已启动");
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 初始化失败: " + t.getMessage());
        }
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
