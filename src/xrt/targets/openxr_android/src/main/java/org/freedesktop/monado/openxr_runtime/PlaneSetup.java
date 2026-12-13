// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import org.freedesktop.monado.openxr_runtime.StereoHands.Vec;

/** Kit geometry is independent of the Android host. Never persist a room origin. */
final class PlaneSetup {
    private static final PlaneCalibration.Geometry KIT = PlaneCalibration.CV10;
    private static final String PLACEMENT = "眼镜和手柄放在同一水平硬面上。从镜腿朝镜头前方看，左 X/Y、右 A/B。面对镜头时左右相反。按键斜朝上，灯环自然放稳。";
    private static volatile SharedPreferences prefs;
    private static volatile Session active;
    private record Motion(long ns, Vec accel, double omega) {}

    private static final class Session {
        final ParallaxRuntimePose runtime;
        final OpticalHands hands;
        final String key;
        volatile Motion imu;
        volatile Panel measuring;
        PlaneCalibration.Alignment saved;
        PlaneCalibration.Result trial;

        Session(ParallaxRuntimePose runtime, OpticalHands hands, String key) {
            this.runtime=runtime;
            this.hands=hands;
            this.key=key;
            Vec up=new Vec(prefs.getFloat(key+"x",0),prefs.getFloat(key+"y",0),prefs.getFloat(key+"z",0));
            if (Math.abs(up.length()-1)<.001 && up.y()>.70) {
                saved=new PlaneCalibration.Alignment(PlaneCalibration.level(up.unit()),
                        prefs.getFloat(key+"L",0),prefs.getFloat(key+"R",0));
                align(saved);
            }
        }

        void align(PlaneCalibration.Alignment value) {
            hands.setAlignment(value);
            runtime.setAlignment(value);
        }
    }

    static void init(Context context) {
        prefs = context.getSharedPreferences("cv10_plane", Context.MODE_PRIVATE);
    }

    static void connect(ParallaxRuntimePose runtime, OpticalHands hands, byte[] calibration, byte[] model) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(calibration);
            byte[] hash = sha.digest(model);
            StringBuilder key = new StringBuilder("cv10_v2_");
            for (int i=0; i<12; i++) key.append(String.format(Locale.ROOT,"%02x",hash[i]&255));
            active = new Session(runtime,hands,key.toString());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static void disconnect(ParallaxRuntimePose runtime) {
        Session s=active;
        if (s != null && s.runtime==runtime) active=null;
    }

    static void motion(Cv10KitReport.Head head, long arrival) {
        Session s=active;
        if (s == null || s.measuring==null) return;
        Motion prev=s.imu;
        if (prev!=null && arrival-prev.ns < 5_000_000L) return;
        // Same change of basis as OpticalHands. Use the locator IMU, not the tablet.
        s.imu=new Motion(arrival, new Vec(head.ay,-head.ax,head.az),
                Math.sqrt(head.gx*head.gx+head.gy*head.gy+head.gz*head.gz));
    }

    static void addButtons(LinearLayout content) {
        for (boolean floor:new boolean[]{false,true}) {
            Button button=new Button(content.getContext());
            button.setText(floor ? "地面校准 · 可选" : "手柄校准 · 无需背景");
            button.setOnClickListener(v -> new Panel(v.getContext(),floor).show());
            content.addView(button);
        }
    }

    private static String labels(PlaneCalibration.Result r) {
        return String.format(Locale.ROOT,"平放时高度变化　左 %+.1f cm　右 %+.1f cm",
                r.changeLeft()*100,r.changeRight()*100);
    }

    private static final class Panel implements Runnable {
        final Session session=active;
        final boolean floor;
        final Context context;
        final LinearLayout body;
        final TextView message;
        final EditText height;
        final Button start, apply, clear, trial;
        long began, epoch;
        double cm;
        OpticalHands.PlaneFrames frames;
        PlaneCalibration collector;
        PlaneCalibration.FloorSamples floorSamples;
        PlaneCalibration.Result result;
        PlaneCalibration.Floor reference;

        Panel(Context context, boolean floor) {
            this.context=context;
            this.floor=floor;
            body=new LinearLayout(context);
            body.setOrientation(LinearLayout.VERTICAL);
            int pad=Math.round(20*context.getResources().getDisplayMetrics().density);
            body.setPadding(pad,pad/2,pad,pad/2);
            if (floor) {
                text("只需眼镜。将眼镜放在水平硬面上，镜头朝向明亮的门框或家具，静置 5 秒。需要背景定位。");
                text("平面离地高度（厘米），放在地面填 0");
                height=new EditText(context);
                height.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
                height.setSingleLine();
                height.setHint("0～250");
                height.setText(prefs.getString("plane_cm",""));
                body.addView(height);
            } else {
                height=null;
                text(PLACEMENT+"\n唤醒两只手柄，分别放在镜头中线两侧，相距 15～25 厘米，离镜头 30～50 厘米。静置 5 秒。");
            }
            message=text("");
            start=button("开始采样",this::begin);
            trial=floor ? null : button("临时试用",this::tryHands);
            apply=button(floor ? "应用到本次定位" : "保存手柄校准",this::save);
            clear=button(floor ? "清除本次地面参考" : "清除手柄校准",this::reset);
            if (session==null) {
                message.setText("请先启用双手柄光学定位，待套件连接后再打开本页。");
                disable();
            } else if (floor && session.runtime.cinema()) {
                message.setText("观影模式固定视点高度。地面校准仅用于空间模式。");
                height.setEnabled(false);
                disable();
            } else idle();
        }

        void disable() {
            for (Button button:new Button[]{start,trial,apply,clear})
                if (button!=null) button.setEnabled(false);
        }

        void idle() {
            result=null;
            reference=null;
            apply.setEnabled(false);
            start.setText("开始采样");
            start.setEnabled(true);
            if (floor) {
                height.setEnabled(true);
                boolean hasFloor=session.runtime.floorActive();
                message.setText((hasFloor ? "地面参考已生效。" : "未设置地面。")+"仅本次定位有效，不修改手柄校准。");
                clear.setEnabled(hasFloor);
            } else {
                boolean testing=session.trial!=null;
                trial.setVisibility(testing ? View.VISIBLE : View.GONE);
                trial.setText(testing ? "结束试用，恢复原设置" : "临时试用");
                trial.setEnabled(testing);
                start.setVisibility(testing ? View.GONE : View.VISIBLE);
                clear.setVisibility(testing ? View.GONE : View.VISIBLE);
                clear.setEnabled(session.saved!=null);
                apply.setEnabled(testing);
                message.setText(testing ? labels(session.trial)+"\n正在试用，尚未保存。戴上眼镜，在 Wolvic 中水平握持并前后移动双手。回到此页保存或恢复，停止定位会结束试用。"
                        : (session.saved==null ? "手柄未校准。" : "已应用手柄校准。")+"无需背景或桌高。手动微调和地面参考保持不变。");
            }
        }

        TextView text(String value) {
            TextView line=new TextView(context);
            line.setTextSize(16);
            line.setText(value);
            body.addView(line);
            return line;
        }

        Button button(String label, Runnable action) {
            Button button=new Button(context);
            button.setText(label);
            button.setOnClickListener(v->action.run());
            body.addView(button);
            return button;
        }

        void show() {
            ScrollView scroll=new ScrollView(context);
            scroll.addView(body);
            AlertDialog dialog=new AlertDialog.Builder(context)
                    .setTitle(floor ? "地面校准 · 华为 6DoF" : "手柄校准 · 华为 6DoF")
                    .setView(scroll).setNegativeButton("关闭",null).create();
            body.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}
                @Override public void onViewDetachedFromWindow(View v) { stop(); }
            });
            dialog.setOnDismissListener(d->stop());
            dialog.show();
        }

        boolean connected() {
            if (session!=null && session==active) return true;
            stop();
            message.setText("定位会话已变化，请重新打开校准。");
            disable();
            return false;
        }

        void begin() {
            if (!connected()) return;
            if (floor) {
                if (reference!=null) { idle(); return; }
                try {
                    cm=Double.parseDouble(height.getText().toString().trim().replace(',','.'));
                    PlaneCalibration.eyeHeight(cm);
                } catch (IllegalArgumentException invalid) {
                    height.setError("请输入 0～250 厘米");
                    return;
                }
                var keyboard=context.getSystemService(android.view.inputmethod.InputMethodManager.class);
                if (keyboard!=null) keyboard.hideSoftInputFromWindow(height.getWindowToken(),0);
                height.clearFocus();
                height.setEnabled(false);
            }
            disable();
            result=null;
            session.imu=null;
            began=System.nanoTime();
            epoch=session.runtime.epoch();
            session.measuring=this;
            if (floor) {
                floorSamples=new PlaneCalibration.FloorSamples(began);
            } else {
                collector=new PlaneCalibration(began);
                frames=new OpticalHands.PlaneFrames();
                session.hands.setPlane(frames);
            }
            run();
        }

        void stop() {
            body.removeCallbacks(this);
            if (session!=null && session.measuring==this) {
                session.measuring=null;
                if (!floor) session.hands.setPlane(null);
            }
        }

        String counts() {
            return floor ? "有效背景定位 "+floorSamples.count()+" 帧"
                    : "左 "+frames.leftCount+" 帧　右 "+frames.rightCount+" 帧　有效 "+collector.count()+" 对";
        }

        public void run() {
            if (!connected() || session.measuring!=this) return;
            long now=System.nanoTime();
            if (now-began<PlaneCalibration.DURATION) {
                Motion m=session.imu;
                if (m!=null && now-m.ns<=50_000_000L) {
                    if (floor) session.runtime.collectFloor(floorSamples,now,m.accel,m.omega);
                    else {
                        var pair=frames.read(now);
                        if (pair!=null) collector.add(pair.ns(),pair.left(),pair.right(),m.accel,m.omega);
                    }
                }
                message.setText("请保持静止，还需 "+(5-(now-began)/1_000_000_000L)+" 秒\n"+counts());
                body.postDelayed(this,40);
                return;
            }
            stop();
            idle();
            try {
                if (epoch!=session.runtime.epoch()) throw new IllegalArgumentException("定位器已重启，请重新采样");
                if (floor) {
                    reference=floorSamples.finish(cm);
                    message.setText(String.format(Locale.ROOT,"镜片中心离地 %.1f 厘米，仅在本次定位生效。\n",reference.eyeHeight()*100)+counts());
                    start.setText("重新填写高度");
                    height.setEnabled(false);
                } else {
                    result=collector.finish(KIT);
                    message.setText(labels(result)+"\n"+counts()+"。可先试用，确认后再保存。");
                    trial.setVisibility(View.VISIBLE);
                    trial.setEnabled(true);
                    start.setText("重新采样");
                }
                apply.setEnabled(true);
            } catch (IllegalArgumentException error) {
                message.setText(error.getMessage()+"。原设置未更改。\n"+counts());
            }
        }

        void tryHands() {
            if (!connected()) return;
            if (session.trial!=null) {
                session.trial=null;
                session.align(session.saved);
            } else if (result!=null) {
                session.trial=result;
                session.align(result.alignment());
            }
            idle();
        }

        void save() {
            if (!connected()) return;
            if (floor) {
                if (!session.runtime.applyFloor(reference,epoch,System.nanoTime())) {
                    idle();
                    message.setText("背景定位已失效，请放稳眼镜重新采样。原设置未更改。");
                    return;
                }
                prefs.edit().putString("plane_cm",height.getText().toString().trim()).apply();
            } else {
                var value=session.trial!=null ? session.trial : result;
                if (value==null) return;
                String key=session.key;
                Vec up=value.up();
                prefs.edit().putFloat(key+"x",(float)up.x()).putFloat(key+"y",(float)up.y()).putFloat(key+"z",(float)up.z())
                        .putFloat(key+"L",(float)value.left()).putFloat(key+"R",(float)value.right()).apply();
                session.trial=null;
                session.saved=value.alignment();
                session.align(session.saved);
            }
            idle();
        }

        void reset() {
            if (!connected()) return;
            if (floor) session.runtime.clearFloor();
            else {
                session.saved=null;
                session.align(null);
                String key=session.key;
                prefs.edit().remove(key+"L").remove(key+"R").remove(key+"x").remove(key+"y").remove(key+"z").apply();
            }
            idle();
        }
    }
}
