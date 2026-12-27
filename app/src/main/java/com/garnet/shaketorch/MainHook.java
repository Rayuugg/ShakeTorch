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

    // 侧边左右（X轴）摇晃波峰阈值（单轴数值比合加速度略小，8.5f 手腕左右轻晃两下即可流畅触发）
    private static final float LATERAL_PEAK_THRESHOLD = 8.5f;
    // 回落低谷阈值（X轴加速度回落到此值以下，确认完成一次侧向甩动）
    private static final float LATERAL_VALLEY_THRESHOLD = 3.5f;
    // 连续两次侧边摇晃的最大总耗时（毫秒）
    private static final long MAX_SHAKE_DURATION_MS = 750L;
    // 触发后的冷却时间（毫秒）
    private static final long COOLDOWN_MS = 1000L;
    // 检测到拿起/移动后的短暂唤醒时长（毫秒）
    private static final long WAKE_WINDOW_MS = 3500L;

    // 状态机阶段：0=等待第一次侧晃波峰，1=已达第一次波峰(等待回落)，2=已回落(等待第二次侧晃波峰)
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

            // 优先使用已剔除重力的 LINEAR_ACCELERATION，保证倾斜握持手机时 X 轴不会受重力分量干扰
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
                        shakeState = 0;
                        return;
                    }

                    // 仅提取 X 轴（屏幕左右侧边方向）的加速度，忽略 Y 轴（上下）和 Z 轴（前后）
                    float lateralAccel = Math.abs(event.values[0]);

                    // 如果是纯原始加速度传感器（无线性传感器降级时），过滤掉静止重力倾向并要求侧向占主导
                    if (!hasLinearAccel) {
                        float y = Math.abs(event.values[1]);
                        float z = Math.abs(event.values[2]);
                        // 侧边摇晃时 X 轴瞬时加速度明显大于 Z 轴前后分量
                        if (lateralAccel <= z) {
                            lateralAccel = 0f;
                        }
                    }

                    if (shakeState > 0 && (now - firstPeakTime > MAX_SHAKE_DURATION_MS)) {
                        shakeState = 0;
                    }

                    if (shakeState == 0) {
                        if (lateralAccel > LATERAL_PEAK_THRESHOLD) {
                            shakeState = 1;
                            firstPeakTime = now;
                        }
                    } else if (shakeState == 1) {
                        if (lateralAccel < LATERAL_VALLEY_THRESHOLD) {
                            shakeState = 2;
                        }
                    } else if (shakeState == 2) {
                        if (lateralAccel > LATERAL_PEAK_THRESHOLD) {
                            shakeState = 0;
                            lastToggleTime = now;
                            toggleTorch(context, cameraManager);
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            }, linearAccel, SensorManager.SENSOR_DELAY_GAME);

            XposedBridge.log("ShakeTorch: 侧边X轴摇晃手电筒监听已启动");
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
            } else {vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
}
if (vibrator != null && vibrator.hasVibrator()) {
vibrator.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
}
} catch (Throwable ignored) {}
}
}
