// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.Canvas;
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
        LayoutParams high = new LayoutParams(0,-1,1);
        LayoutParams low = new LayoutParams(0,-1,1);
        high.bottomMargin = low.topMargin = Cv10PhonePadSkin.dp(this,24);
        controls.addView(left,high);
        controls.addView(new Diamond(c,false),low);
        controls.addView(right,low);
        controls.addView(new Diamond(c,true),high);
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
    private void send() {
        int[] report = state.clone();
        if (left.clicked) report[0] |= 64;
        if (right.clicked) report[0] |= 128;
        sink.report(report);
    }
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
        final Cv10StickSkin skin = new Cv10StickSkin(this);
        final int index;
        final android.view.ViewConfiguration config;
        int pointer = -1;
        float downX,downY,lastX,lastY;
        long lastTap = -1;
        boolean clicked, tapCandidate;
        Stick(Context c,int index,String description) {
            super(c); this.index=index; config=android.view.ViewConfiguration.get(c);
            setContentDescription(description); setFocusable(true);
        }
        void reset() {
            pointer=-1; clicked=false; tapCandidate=false; lastTap=-1;
            skin.release();
        }
        float radius() { return Math.min(Cv10PhonePadSkin.dp(this,72),Math.min(getWidth(),getHeight())*.44f); }
        @Override protected void onDraw(Canvas canvas) {
            skin.draw(canvas,getWidth()/2f,getHeight()/2f,radius());
        }
        private void move(float px,float py) {
            float r=Math.max(1,radius()), x=(px-getWidth()/2f)/r, y=(getHeight()/2f-py)/r;
            float length=Math.max(1,(float)Math.hypot(x,y));
            x/=length; y/=length;
            skin.move(x,y,clicked);
            state[index]=Math.round(x*32767); state[index+1]=Math.round(y*32767);
            if (Math.hypot(px-downX,py-downY)>config.getScaledTouchSlop()) tapCandidate=false;
            send();
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            int action=e.getActionMasked();
            if (action==MotionEvent.ACTION_DOWN) {
                pointer=e.getPointerId(0); downX=e.getX(); downY=e.getY();
                clicked=lastTap>=0 && e.getEventTime()-lastTap<=android.view.ViewConfiguration.getDoubleTapTimeout()
                        && Math.hypot(downX-lastX,downY-lastY)<=config.getScaledDoubleTapSlop();
                lastTap=-1; tapCandidate=!clicked;
                if (clicked) performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                move(downX,downY);
            } else if (action==MotionEvent.ACTION_MOVE) {
                int i=e.findPointerIndex(pointer);
                if (i>=0) move(e.getX(i),e.getY(i));
            } else if (action==MotionEvent.ACTION_POINTER_DOWN) {
                tapCandidate=false;
            } else if (action==MotionEvent.ACTION_CANCEL || action==MotionEvent.ACTION_UP ||
                    action==MotionEvent.ACTION_POINTER_UP && e.getPointerId(e.getActionIndex())==pointer) {
                boolean tap=action==MotionEvent.ACTION_UP && tapCandidate &&
                        e.getEventTime()-e.getDownTime()<android.view.ViewConfiguration.getLongPressTimeout() &&
                        Math.hypot(e.getX()-downX,e.getY()-downY)<=config.getScaledTouchSlop();
                reset();
                if (tap) { lastTap=e.getEventTime(); lastX=downX; lastY=downY; }
                state[index]=0; state[index+1]=0; send();
            }
            return true;
        }
    }
}
