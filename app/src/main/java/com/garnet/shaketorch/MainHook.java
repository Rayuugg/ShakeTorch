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

    // 摇晃触发阈值 (14.0f 兼顾手腕轻甩与防误触)
    private static final float SHAKE_THRESHOLD = 14.0f;
    // 连续两次峰值之间的最大间隔 (毫秒)
    private static final long SHAKE_INTERVAL_MS = 500L;
    // 触发后的冷却时间 (毫秒)
    private static final long COOLDOWN_MS = 1500L;
    // 检测到拿起/移动后的短暂唤醒时长 (毫秒)，保证有充足时间完成摇晃且不耗电
    private static final long WAKE_WINDOW_MS = 3500L;

    private boolean isInitialized = false;
    private boolean isTorchOn = false;
    private volatile boolean isPocketCovered = false;
    private long lastShakePeakTime = 0L;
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

            // 1. 初始化局部唤醒锁 (仅唤醒 CPU 处理传感器数据，不点亮屏幕)
            if (powerManager != null) {
                motionWakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "ShakeTorch:MotionWakeLock"
                );
                motionWakeLock.setReferenceCounted(false);
            }

            // 2. 查找后置带闪光灯的摄像头 ID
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

            // 3. 监听系统手电筒状态变化
            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (backCameraId.equals(cameraId)) {
                        isTorchOn = enabled;
                    }
                }
            }, null);

            // 4. 注册距离传感器 (防口袋误触)
            Sensor proximitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);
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

            // 5. 注册显著运动传感器 (硬件协处理器级别低功耗唤醒，解决深度休眠首次摇晃无响应)
            Sensor sigMotionSensor = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION);
            if (sigMotionSensor != null) {
                significantMotionListener = new TriggerEventListener() {
                    @Override
                    public void onTrigger(TriggerEvent event) {
                        // 手机从静止被拿起/晃动，申请 3.5 秒超时唤醒锁让加速度传感器全速接收数据
                        if (motionWakeLock != null) {
                            try {
                                motionWakeLock.acquire(WAKE_WINDOW_MS);
                            } catch (Throwable ignored) {}
                        }
                        // 显著运动传感器为一次性触发器，触发后需立即重新注册下一次监听
                        sensorManager.requestTriggerSensor(this, sigMotionSensor);
                    }
                };
                sensorManager.requestTriggerSensor(significantMotionListener, sigMotionSensor);
            }

            // 6. 注册加速度传感器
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

                    // 防口袋误触：熄屏且被遮挡时拒绝开启手电筒（已开启时允许摇晃关闭）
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

            XposedBridge.log("ShakeTorch: 摇晃手电筒+深度休眠唤醒监听已启动");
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
            // 手电筒成功切换后主动释放唤醒锁，避免多余耗电
            if (motionWakeLock != null && motionWakeLock.isHeld()) {
                motionWakeLock.release();
            }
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
