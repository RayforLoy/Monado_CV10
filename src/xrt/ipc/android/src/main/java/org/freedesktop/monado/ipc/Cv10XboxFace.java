// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import java.util.Arrays;

/** Full-state reports use Windows XINPUT_GAMEPAD button bits and positive-up stick axes. */
final class Cv10XboxFace extends LinearLayout {
    interface Sink { void report(int[] state); }
    private final int[] state = new int[7];
    private final Sink sink;
    private final Stick left, right;
    Cv10XboxFace(Context c, Context strings, Sink sink, Runnable menu) {
        super(c); this.sink=sink;
        setOrientation(VERTICAL); setGravity(Gravity.CENTER);
        int pad=Cv10PhonePadSkin.dp(this,8);
        setPadding(pad,pad,pad,pad);
        setBackground(Cv10PhonePadSkin.shell(this,0xff25303a,28));
        LinearLayout shoulders=row(), controls=row(), center=row();
        key(shoulders,"LT",0,5); key(shoulders,"LB",256,0);
        Button options=button(shoulders,strings.getString(R.string.pad_hold));
        options.setOnLongClickListener(v->{ menu.run(); return true; });
        options.setOnClickListener(v->{ if (v.isAccessibilityFocused() || !v.isInTouchMode()) menu.run(); });
        key(shoulders,"RB",512,0); key(shoulders,"RT",0,6);
        left = new Stick(c,1,strings.getString(R.string.pad_left));
        right = new Stick(c,3,strings.getString(R.string.pad_right));
        controls.addView(left,new LayoutParams(0,-1,1));
        controls.addView(new Diamond(c,false),new LayoutParams(0,-1,1));
        controls.addView(right,new LayoutParams(0,-1,1));
        controls.addView(new Diamond(c,true),new LayoutParams(0,-1,1));
        key(center,"L3",64,0); key(center,"View",32,0); key(center,"Menu",16,0); key(center,"R3",128,0);
        addView(shoulders,new LayoutParams(-1,-2)); addView(controls,new LayoutParams(-1,0,1)); addView(center,new LayoutParams(-1,-2));
    }
    private LinearLayout row() { return new LinearLayout(getContext()); }
    /** Left, top, right and bottom keys share the same geometry as a physical four-way cluster. */
    private final class Diamond extends FrameLayout {
        Diamond(Context context, boolean letters) {
            super(context);
            String[] labels = letters ? new String[]{"X","Y","B","A"} : new String[]{"◀","▲","▶","▼"};
            int[] bits = letters ? new int[]{16384,32768,8192,4096} : new int[]{4,1,8,2};
            int[] accents = {0xff8fcaff,0xffffd678,0xffff9293,0xff90e0a2};
            for (int i=0; i<4; i++) {
                Button b = new Button(context);
                b.setText(labels[i]); b.setTextSize(18); b.setAllCaps(false);
                b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                bindKey(b,bits[i],0);
                Cv10PhonePadSkin.keycap(b,letters ? accents[i] : 0xffd9e1de,letters);
                addView(b);
            }
        }
        @Override protected void onMeasure(int wSpec,int hSpec) {
            int w=MeasureSpec.getSize(wSpec), h=MeasureSpec.getSize(hSpec);
            int diameter=Math.min(Cv10PhonePadSkin.dp(this,72), Math.min(w,h)/3);
            int spec=MeasureSpec.makeMeasureSpec(diameter,MeasureSpec.EXACTLY);
            for (int i=0; i<4; i++) getChildAt(i).measure(spec,spec);
            setMeasuredDimension(w,h);
        }
        @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
            int size=getChildAt(0).getMeasuredWidth();
            int half=size, x=(r-l-size)/2, y=(b-t-size)/2;
            for (int i=0;i<4;i++) {
                int dx=i==0 ? -half : i==2 ? half : 0;
                int dy=i==1 ? -half : i==3 ? half : 0;
                getChildAt(i).layout(x+dx,y+dy,x+dx+size,y+dy+size);
            }
        }
    }
    private Button button(LinearLayout row,String label) {
        Button b=new Button(getContext()); b.setAllCaps(false); b.setText(label); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(0,0,0,0); Cv10PhonePadSkin.style(b); row.addView(b,new LayoutParams(0,-2,1)); return b;
    }
    private void send() { sink.report(state.clone()); }
    void neutral() {
        Arrays.fill(state,0); left.reset(); right.reset(); send();
    }
    private void press(int bit,int axis,boolean down,int magnitude) {
        if (axis!=0) state[axis]=down ? magnitude : 0;
        else if (down) state[0]|=bit; else state[0]&=~bit;
        send();
    }
    private void key(LinearLayout row,String name,int bit,int axis) {
        bindKey(button(row,name),bit,axis);
    }
    private void bindKey(Button b,int bit,int axis) {
        b.setOnTouchListener((v,e)->{
            switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                v.setPressed(true); v.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                press(bit,axis,true,255); return true;
            case MotionEvent.ACTION_MOVE:
                if (axis!=0) press(bit,axis,true,Math.max(0,Math.min(255,Math.round(255*(1-e.getY()/Math.max(1,v.getHeight()))))));
                return true;
            case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL:
                v.setPressed(false); press(bit,axis,false,0);
                if (e.getActionMasked()==MotionEvent.ACTION_UP) v.performClick(); return true;
            default: return true;
            }
        });
        b.setOnClickListener(v->{ if (v.isAccessibilityFocused() || !v.isInTouchMode()) {
            press(bit,axis,true,255); v.postDelayed(()->press(bit,axis,false,0),65);
        } });
    }
    private final class Stick extends View {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final int index;
        float x,y;
        Stick(Context c,int index,String description) { super(c); this.index=index; setContentDescription(description); setFocusable(true); }
        void reset() { x=y=0; invalidate(); }
        float radius() { return Math.min(Cv10PhonePadSkin.dp(this,80),Math.min(getWidth(),getHeight())*.44f); }
        @Override protected void onDraw(Canvas canvas) {
            float cx=getWidth()/2f, cy=getHeight()/2f, r=radius(); if (r<1) return;
            paint.setColor(0xff68767b); canvas.drawCircle(cx,cy,r,paint);
            paint.setColor(0xff121b21); canvas.drawCircle(cx,cy,r*.94f,paint);
            paint.setColor(0xff26343b); canvas.drawCircle(cx,cy,r*.82f,paint);
            paint.setShader(new RadialGradient(cx+x*r*.55f-r*.15f,cy-y*r*.55f-r*.2f,r*.8f,
                0xff81939b,0xff33424c,Shader.TileMode.CLAMP));
            canvas.drawCircle(cx+x*r*.55f,cy-y*r*.55f,r*.46f,paint); paint.setShader(null);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            switch(e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: case MotionEvent.ACTION_MOVE:
                float r=Math.max(1,radius()); x=(e.getX()-getWidth()/2f)/r; y=(getHeight()/2f-e.getY())/r;
                float length=(float)Math.hypot(x,y); if (length>1) { x/=length; y/=length; } break;
            case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL: x=y=0; break;
            default: return true;
            }
            state[index]=Math.round(x*32767); state[index+1]=Math.round(y*32767); send(); invalidate(); return true;
        }
    }
}
