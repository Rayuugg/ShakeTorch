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

    private static final float FIRST_SHAKE_PEAK = 8.2f;    // 第一下甩动的波峰阈值
    private static final float SECOND_SHAKE_START = 6.5f;  // 第二下刚起步即触发的阈值（略低，保证起步瞬间秒亮）
    private static final float VALLEY_THRESHOLD = 4.5f;    // 动作间隙回落阈值
    private static final float AXIS_DOMINANCE_RATIO = 1.6f;// X轴必须明显大于Y/Z轴的倍数，严格屏蔽非侧面摇晃
    private static final long MAX_SHAKE_DURATION_MS = 950L;// 两下之间的最大允许耗时
    private static final long COOLDOWN_MS = 1000L;         // 触发冷却时间
    private static final long WAKE_WINDOW_MS = 3500L;      // 显著运动唤醒窗口

    // 状态机：
    // 0 = 等待第一下起手(波峰1)
    // 1 = 第一下起手中，等待过半回落
    // 2 = 等待第一下收尾(反向波峰2)
    // 3 = 第一下已完成，等待进入第二下前的短暂停顿回落
    // 4 = 就绪！第二下刚起步跨过 SECOND_SHAKE_START 瞬间立即触发
    private int state = 0;
    private int firstDirection = 0;
    private long shakeStartTime = 0L;

    private boolean isInitialized = false;
    private volatile boolean isTorchOn = false;
    private volatile boolean isPocketCovered = false;
    private long lastToggleTime = 0L;
    private String backCameraId = null;

    private PowerManager.WakeLock motionWakeLock = null;
    private TriggerEventListener significantMotionListener = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.systemui".equals(lpparam.packageName)) return;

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
                motionWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeTorch:MotionWakeLock");
                motionWakeLock.setReferenceCounted(false);
            }

            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lensFacing = chars.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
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
                            try { motionWakeLock.acquire(WAKE_WINDOW_MS); } catch (Throwable ignored) {}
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

            sensorManager.registerListener(new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    long now = System.currentTimeMillis();
                    if (now - lastToggleTime < COOLDOWN_MS) return;

                    boolean isScreenOff = (powerManager != null && !powerManager.isInteractive());
                    if (!isTorchOn && isScreenOff && isPocketCovered) {
                        resetState();
                        return;
                    }

                    float rawX = event.values[0];
                    float absX = Math.abs(rawX);
                    float absY = Math.abs(event.values[1]);
                    float absZ = Math.abs(event.values[2]);

                    // 严格方向过滤：当存在明显动作时，如果上下(Y)或前后(Z)分量过大，直接判定为非侧边摇晃并重置
                    float maxOtherAxis = Math.max(absY, absZ);
                    if (maxOtherAxis > 4.0f && absX < maxOtherAxis * AXIS_DOMINANCE_RATIO) {
                        resetState();
                        return;
                    }

                    if (state > 0 && (now - shakeStartTime > MAX_SHAKE_DURATION_MS)) {
                        resetState();
                    }

                    int dir = (rawX > 0) ? 1 : -1;

                    switch (state) {
                        case 0: // 等待第一下起手
                            if (absX > FIRST_SHAKE_PEAK && absX > maxOtherAxis * AXIS_DOMINANCE_RATIO) {
                                state = 1;
                                firstDirection = dir;
                                shakeStartTime = now;
                            }
                            break;
                        case 1: // 等待第一下中段回落
                            if (absX < VALLEY_THRESHOLD) {
                                state = 2;
                            }
                            break;
                        case 2: // 等待第一下收尾（反方向回拉）
                            if (absX > FIRST_SHAKE_PEAK && dir != firstDirection && absX > maxOtherAxis * AXIS_DOMINANCE_RATIO) {
                                state = 3;
                            }
                            break;
                        case 3: // 第一下已完整结束，等待进入第二下前的停顿回落
                            if (absX < VALLEY_THRESHOLD) {
                                state = 4;
                            }
                            break;
                        case 4: // 第二下刚起步（跨过 6.5f 即刻秒开/秒关！）
                            if (absX > SECOND_SHAKE_START && absX > maxOtherAxis * AXIS_DOMINANCE_RATIO) {
                                resetState();
                                lastToggleTime = now;
                                toggleTorch(context, cameraManager);
                            }
                            break;
                    }
                }
                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            }, linearAccel, SensorManager.SENSOR_DELAY_GAME);

            XposedBridge.log("ShakeTorch: 纯侧边X轴-第二下起步秒触发监听已启动");
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch 初始化失败: " + t.getMessage());
        }
    }

    private void resetState() {
        state = 0;
        firstDirection = 0;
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
