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

    // 侧边左右（X轴）摇晃波峰阈值（保持 8.5f 轻晃省力手感）
    private static final float LATERAL_PEAK_THRESHOLD = 8.5f;
    // 回落低谷阈值（确认完成单向甩动，准备接收反向动作）
    private static final float LATERAL_VALLEY_THRESHOLD = 3.5f;
    // 需要累计的有效半周期波峰次数：4 次 = 完整的“左-右-左-右”两下摇晃
    private static final int REQUIRED_PEAK_COUNT = 4;
    // 完成整套“摇两下”动作的最大总耗时（放宽至 1100ms，从容不迫）
    private static final long MAX_SHAKE_DURATION_MS = 1100L;
    // 触发后的冷却时间（毫秒）
    private static final long COOLDOWN_MS = 1000L;
    // 检测到拿起/移动后的短暂唤醒时长（毫秒）
    private static final long WAKE_WINDOW_MS = 3500L;

    // 方向状态机变量
    private int peakCount = 0;          // 已累计的反向波峰数 (0 ~ 4)
    private int lastPeakDirection = 0;  // 上一次波峰方向：1=正向，-1=负向，0=无
    private boolean readyForNextPeak = true; // 是否已回落到低谷，准备接收下一个反向波峰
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

                    // 保留正负符号以区分向左（正/负）还是向右（反方向）
                    float rawX = event.values[0];
                    float absX = Math.abs(rawX);

                    if (!hasLinearAccel) {
                        float z = Math.abs(event.values[2]);
                        if (absX <= z) {
                            absX = 0f;
                        }
                    }

                    // 超过 1100ms 未完成整套两下摇晃，自动重置计数
                    if (peakCount > 0 && (now - firstPeakTime > MAX_SHAKE_DURATION_MS)) {
                        resetShakeState();
                    }

                    // 1. 检测加速度回落到低谷，解锁下一次波峰接收
                    if (!readyForNextPeak && absX < LATERAL_VALLEY_THRESHOLD) {
                        readyForNextPeak = true;
                    }

                    // 2. 达到波峰阈值且处于可接收状态
                    if (readyForNextPeak && absX > LATERAL_PEAK_THRESHOLD) {
                        int currentDirection = (rawX > 0) ? 1 : -1;

                        // 必须是首次波峰，或者与上一次波峰方向相反（确保是真正的左右往返摇晃）
                        if (peakCount == 0 || currentDirection != lastPeakDirection) {
                            if (peakCount == 0) {
                                firstPeakTime = now;
                            }
                            peakCount++;
                            lastPeakDirection = currentDirection;
                            readyForNextPeak = false;

                            // 累计满 4 个交替方向波峰（完整摇两下），触发手电筒切换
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

            XposedBridge.log("ShakeTorch: 侧边X轴严格摇两下（4交替波峰）监听已启动");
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
            if (torchEnabled) {motionWakeLock.acquire(15 * 60 * 1000L);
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
