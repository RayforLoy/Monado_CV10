// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/** The VR pad and the two XInput sticks share the same moving cap and fixed socket. */
final class Cv10StickSkin {
    private final View host;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Shader rim = gradient(0xff69717d,0xff22272d,0xff505660);
    private final Shader well = gradient(0xff080a0d,0xff11151a,0xff3c424a);
    private final Shader edge = gradient(0xff8c959f,0xff434953,0xff1a1d22);
    private final Shader rubber = new RadialGradient(16,21,69,0xff505761,0xff2e333c,Shader.TileMode.CLAMP);
    private final ValueAnimator spring = ValueAnimator.ofFloat(1f,0f);
    private float x,y,startX,startY;
    private boolean pressed;

    Cv10StickSkin(View host) {
        this.host = host;
        spring.setDuration(120);
        spring.setInterpolator(new android.view.animation.DecelerateInterpolator());
        spring.addUpdateListener(a -> {
            float t = (float)a.getAnimatedValue();
            x = startX*t; y = startY*t; host.invalidate();
        });
    }
    private static Shader gradient(int a,int b,int c) {
        return new LinearGradient(-60,-76,60,76,new int[]{a,b,c},null,Shader.TileMode.CLAMP);
    }
    void move(float nx,float ny,boolean down) {
        spring.cancel();
        x=nx; y=ny; pressed=down; host.invalidate();
    }
    void release() {
        pressed=false;
        if (host.isAttachedToWindow() && (x!=0 || y!=0) && ValueAnimator.areAnimatorsEnabled()) {
            startX=x; startY=y; spring.start();
        } else move(0,0,false);
        host.invalidate();
    }
    private void disc(Canvas c,float x,float y,float r,int color,Shader material) {
        paint.setColor(color); paint.setShader(material); paint.setStyle(Paint.Style.FILL);
        c.drawCircle(x,y,r,paint);
        paint.setShader(null);
    }
    void draw(Canvas c,float cx,float cy,float radius) {
        if (radius <= 0) return;
        c.save(); c.translate(cx,cy); c.scale(radius/100f,radius/100f);
        disc(c,0,1,100,0xffffffff,rim);
        disc(c,0,0,94,0xff101216,null);
        disc(c,0,0,92,0xffffffff,well);
        paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.3f); paint.setColor(0xff5b636b);
        c.drawArc(-91,-91,91,91,18,76,false,paint);
        c.translate(x*40,-y*40);
        disc(c,3,pressed ? 3 : 7,51,0x99000000,null);
        if (pressed) c.scale(.94f,.94f);
        disc(c,0,0,50,pressed ? 0xff65a89a : 0xff69717d,null);
        disc(c,0,0,48,0xffffffff,edge);
        disc(c,0,0,41,0xffffffff,rubber);
        paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.4f);
        for (int i=0;i<24;i++) {
            paint.setColor(0xff282c32); c.drawLine(0,-44,0,-47,paint); c.rotate(15);
        }
        paint.setColor(0xff69717d); c.drawArc(-37,-37,37,37,35,85,false,paint);
        paint.setColor(0xff22262d); c.drawArc(-37,-37,37,37,215,90,false,paint);
        c.restore();
    }
}
