package org.freedesktop.monado.openxr_runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.freedesktop.monado.openxr_runtime.GyroPose.Rotation;

/** Short-exposure LED matching, in metres in the locator IMU frame. One processing thread. */
final class StereoHands {
    record Vec(double x, double y, double z) {
        Vec plus(Vec b) { return new Vec(x+b.x, y+b.y, z+b.z); }
        Vec minus(Vec b) { return new Vec(x-b.x, y-b.y, z-b.z); }
        Vec scale(double s) { return new Vec(x*s, y*s, z*s); }
        double dot(Vec b) { return x*b.x+y*b.y+z*b.z; }
        Vec cross(Vec b) { return new Vec(y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x); }
        double length() { return Math.sqrt(dot(this)); }
        Vec unit() { return scale(1/length()); }
        Vec rotate(Rotation q) {
            var axis = new Vec(q.x(),q.y(),q.z());
            var t = axis.cross(this).scale(2);
            return plus(t.scale(q.w())).plus(axis.cross(t));
        }
    }
    record Fit(Vec center, Rotation rotation, int count, double rms, long leftMask, long rightMask) {}
    record Pair(Fit left, Fit right) {}
    private record Match(Vec point, int left, int right) {}
    private record Triangle(double a, double b, double c, Rotation inverse, Vec mean) {}
    private static final int W = 640, H = 480, LIMIT = 36;
    private static final int MAX_PAIRS = 92;
    private final int[] queue = new int[W*H];
    private final Camera first, second;
    private final Model left, right;
    private final Vec[] raysA = new Vec[LIMIT], raysB = new Vec[LIMIT];
    private final Match[] pairs = new Match[MAX_PAIRS];
    private int size;
    private final double[][] distances = new double[MAX_PAIRS][MAX_PAIRS];

    private static final class Camera {
        final double fx, fy, cx, cy;
        final double[] d;
        final Rotation q;
        final Vec origin;

        Camera(Cv10KitCalibration.CameraCalibration camera) {
            var k = camera.intrinsics;
            fx=k[0]; fy=k[1]; cx=k[2]; cy=k[3];
            d=camera.distortion;
            var m=camera.tbc;
            q=new Rotation(m[0],m[1],m[2],m[3]).normalized();
            origin=new Vec(m[4],m[5],m[6]);
        }

        Vec ray(double u, double v) {
            double x=(u-cx)/fx, y=(v-cy)/fy, r=Math.hypot(x,y), t=r;
            for(int i=0;i<8;i++) {
                double a=t*t;
                double f=t*(1+a*(d[0]+a*(d[1]+a*(d[3]+a*d[4]))))-r;
                double df=1+a*(3*d[0]+a*(5*d[1]+a*(7*d[3]+a*9*d[4])));
                if (!(df>0.1)) return null;
                t-=f/df;
                if (Math.abs(f)<1e-9) break;
            }
            if (!(t>=0 && t<1.53)) return null;
            double s=r<1e-10 ? 1 : Math.sin(t)/r;
            return new Vec(x*s,y*s,Math.cos(t)).rotate(q);
        }
    }

    private static Rotation basis(Vec a, Vec b, Vec c) {
        Vec x=b.minus(a).unit(), z=x.cross(c.minus(a)).unit(), y=z.cross(x);
        return Rotation.fromBasis(new double[]{x.x,y.x,z.x,0,x.y,y.y,z.y,0,x.z,y.z,z.z,0}).normalized();
    }

    private static final class Model {
        final Vec[] leds=new Vec[16];
        final List<Triangle> seeds=new ArrayList<>();
        Fit best, previous;
        final int[] bestPairs = new int[16];
        long previousNs;

        Model(ByteBuffer data, int base) throws IOException {
            for(int i=0;i<16;i++) {
                int p=base+0x1a8+28*i;
                Vec v=new Vec(data.getFloat(p),data.getFloat(p+4),data.getFloat(p+8));
                if (!(v.length()<0.09)) throw new IOException("Invalid kit LED geometry");
                leds[i]=v;
            }
            for(Vec a:leds) for(Vec b:leds) for(Vec c:leds) {
                if (a==b || a==c || b==c) continue;
                double ab=b.minus(a).length(), ac=c.minus(a).length(), bc=c.minus(b).length();
                if(ab<0.044 || ac>ab+0.012 || bc>ab+0.012 || ac>bc+0.012) continue;
                if(b.minus(a).cross(c.minus(a)).length()<0.001) continue;
                seeds.add(new Triangle(ab,ac,bc,basis(a,b,c).inverse(),a.plus(b).plus(c).scale(1./3)));
            }
        }
    }

    private final boolean onPlane;
    private final double midY;

    StereoHands(byte[] locator, byte[] template) throws IOException {
        this(locator, template, false);
    }

    StereoHands(byte[] locator, byte[] template, boolean onPlane) throws IOException {
        this.onPlane = onPlane;
        var cameras=Cv10KitCalibration.locatorCameras(locator);
        first=new Camera(cameras[0]);
        second=new Camera(cameras[1]);
        midY=(first.origin.y+second.origin.y)*.5;
        if (template.length!=0x1c38) throw new IOException("Missing kit LED geometry");
        var data=ByteBuffer.wrap(template).order(ByteOrder.LITTLE_ENDIAN);
        left=new Model(data,0);
        right=new Model(data,0xc18);
    }

    // Short-exposure buffers are exclusively owned by this worker. Flood fill consumes them.
    // Classical two-level detection matching the PC HandlerDLL BlobDetection path:
    // strong seeds (threshold 180) grow into weak components (threshold 50) with
    // 4-connectivity; the centroid is intensity-weighted for subpixel stability.
    private int spots(Camera camera, byte[] image, Vec[] rays) {
        int count=0;
        for(int i=0;i<W*H;i++) {
            if((image[i]&255)<180) continue;
            int n=1;
            double sx=0, sy=0, sw=0;
            queue[0]=i;
            int seed=image[i]&255;
            image[i]=0;
            sx+=(i%W)*(seed-45); sy+=(i/W)*(seed-45); sw+=seed-45;
            for(int j=0;j<n;j++) {
                int p=queue[j], x=p%W, y=p/W;
                // 4-connectivity, matching connectedComponentsWithStats(...,4,...)
                int[] nb = {p-1, p+1, p-W, p+W};
                for(int k : nb) {
                    if(k<0 || k>=W*H) continue;
                    int kx=k%W;
                    if(Math.abs(kx-x)>1) continue;
                    int v=image[k]&255;
                    if(v<50) continue;
                    image[k]=0;
                    queue[n++]=k;
                    double w=v-45;
                    sx+=kx*w; sy+=(k/W)*w; sw+=w;
                }
            }
            if(n<2 || n>180) continue;
            Vec ray=camera.ray(sx/sw,sy/sw);
            if(ray==null) continue;
            if(count>=LIMIT) return 0;
            rays[count++]=ray;
        }
        return count;
    }

    private boolean triangulate(int na,int nb) {
        Vec offset=second.origin.minus(first.origin);
        size=0;
        for(int i=0;i<na;i++) for(int j=0;j<nb;j++) {
            Vec a=raysA[i], b=raysB[j];
            double cos=a.dot(b), denom=1-cos*cos;
            if (denom<0.005) continue;
            double z=(offset.dot(a)-cos*offset.dot(b))/denom;
            double w=cos*z-offset.dot(b);
            if(z<0.14 || w<0.14 || z>1.15 || w>1.15) continue;
            Vec p=first.origin.plus(a.scale(z)), q=second.origin.plus(b.scale(w));
            if(p.minus(q).length()>0.012*Math.min(z,w)) continue;
            if(size>=MAX_PAIRS) return false;
            pairs[size++]=new Match(p.plus(q).scale(0.5),i,j);
        }
        for(int i=0;i<size;i++) for(int j=0;j<i;j++) {
            Match a=pairs[i], b=pairs[j];
            distances[i][j]=distances[j][i]=(a.left==b.left || a.right==b.right) ?
                    1 : a.point.minus(b.point).length();
        }
        return size>=2;
    }

    // Squared angular residual, in equivalent pixels at the principal point.
    private static double error(Vec v, Vec ray) {
        double along=v.dot(ray);
        if(along<=0) return 1e9;
        return Math.max(0, v.dot(v)/(along*along)-1)*236*236;
    }

    private final int[] candidatePairs = new int[16];

    private void score(Model model, Vec center, Rotation rotation) {
        long usedA=0, usedB=0;
        int count=0;
        double total=0;
        for(int l=0;l<16;l++) {
            Vec point=model.leds[l].rotate(rotation).plus(center);
            Vec a=point.minus(first.origin), b=point.minus(second.origin);
            double best=2*2.6*2.6;
            int chosen=-1;
            for(int k=0;k<size;k++) {
                Match m=pairs[k];
                if((usedA&(1L<<m.left))!=0 || (usedB&(1L<<m.right))!=0) continue;
                double e=error(a,raysA[m.left]);
                if(e>best) continue;
                e+=error(b,raysB[m.right]);
                if(e<best) { best=e; chosen=k; }
            }
            candidatePairs[l]=chosen;
            if(chosen>=0) {
                usedA|=1L<<pairs[chosen].left;
                usedB|=1L<<pairs[chosen].right;
                total+=best;
                count++;
            }
            if(count+15-l<5) return;
        }
        double rms=Math.sqrt(total/(2*count));
        if(count<5 || rms>1.7) return;
        if (!onPlane && !consistent(model, center)) return;
        Fit prev=model.best;
        if(prev==null || count>prev.count || (count==prev.count && rms<prev.rms)) {
            model.best=new Fit(center,rotation,count,rms,usedA,usedB);
            System.arraycopy(candidatePairs, 0, model.bestPairs, 0, 16);
        }
    }

    // The seed uses three triangulated points. Refine with all the same verified
    // correspondences so variations in the winning triangle move the ring less.
    private Fit refine(Model model) {
        Fit seed = model.best;
        if (seed == null) return null;
        for (int i=0; i<16; i++) {
            offsets[i] = model.leds[i].rotate(seed.rotation);
            int k = model.bestPairs[i];
            idsA[i] = k < 0 ? -1 : pairs[k].left;
            idsB[i] = k < 0 ? -1 : pairs[k].right;
        }
        if (!solve(seed.center)) return seed;
        Vec step = new Vec(normal[0][6], normal[1][6], normal[2][6]);
        Rotation rot = Rotation.fromVector(normal[3][6], normal[4][6], normal[5][6])
                .multiply(seed.rotation).normalized();
        if (step.length() > .012 || (!onPlane && !worn(rot)) || rot.errorDegrees(seed.rotation) > 8) return seed;
        Vec center = seed.center.plus(step);
        double sum = 0;
        for (int i=0; i<16; i++) {
            if (idsA[i] < 0) continue;
            Vec point = center.plus(model.leds[i].rotate(rot));
            double e = error(point.minus(first.origin), raysA[idsA[i]])
                     + error(point.minus(second.origin), raysB[idsB[i]]);
            if (e > 2*2.6*2.6) return seed;
            sum += e;
        }
        double rms = Math.sqrt(sum / (2 * seed.count));
        return rms < seed.rms ? new Fit(center, rot, seed.count, rms, seed.leftMask, seed.rightMask) : seed;
    }

    private void tryTriangle(Model model, int i,int j,int k) {
        double a=distances[i][j], b=distances[i][k], c=distances[j][k];
        Vec p=pairs[i].point,q=pairs[j].point,r=pairs[k].point;
        Rotation frame=basis(p,q,r);
        Vec mean=p.plus(q).plus(r).scale(1./3);
        double eps=Math.max(.005,Math.min(.011,mean.length()*.017));
        for(Triangle t:model.seeds) {
            if(Math.abs(t.a-a)>eps || Math.abs(t.b-b)>eps || Math.abs(t.c-c)>eps) continue;
            Rotation rot=frame.multiply(t.inverse);
            if (!onPlane && !worn(rot)) continue;
            Vec center=mean.minus(t.mean.rotate(rot));
            // Only the explicit resting calibration has a prescribed X/Y-left, A/B-right
            // layout. The rings rest at a roll that is not valid for the worn filter.
            if (onPlane && ((model==left ? midY-center.y : center.y-midY) < .025 ||
                    center.z < -.65 || center.z > -.15)) continue;
            score(model,center,rot);
        }
    }

    private static boolean worn(Rotation rot) {
        // Handedness of mirrored rings is ambiguous when the controller is upside down.
        return 2*(rot.x()*rot.z()+rot.y()*rot.w()) > 0.45 &&
               1-2*(rot.x()*rot.x()+rot.z()*rot.z()) < -0.35;
    }

    // When one view clips the ring, use the last rotation only to find correspondences.
    // Every accepted translation must still be constrained by new rays in BOTH eyes.
    private final Vec[] offsets = new Vec[16];
    private final int[] idsA = new int[16], idsB = new int[16];
    private final double[][] normal = new double[6][7];
    private final double[] row = new double[7];

    private int nearest(Vec v, Vec[] rays, int n, long used, double limit) {
        int index = -1;
        for (int i = 0; i < n; i++) {
            if ((used & (1L << i)) != 0) continue;
            double e = error(v, rays[i]);
            if (e < limit) {
                limit = e;
                index = i;
            }
        }
        return index;
    }

    private Fit match(Vec center, Rotation rot, int na, int nb, double limit, Fit other) {
        long takenA = other == null ? 0 : other.leftMask;
        long takenB = other == null ? 0 : other.rightMask;
        long maskA = 0, maskB = 0;
        int shared = 0;
        double sum = 0;
        for (int i = 0; i < 16; i++) {
            Vec p = center.plus(offsets[i]);
            Vec a = p.minus(first.origin), b = p.minus(second.origin);
            int u = idsA[i] = nearest(a, raysA, na, takenA | maskA, limit);
            int v = idsB[i] = nearest(b, raysB, nb, takenB | maskB, limit);
            if (u >= 0) {
                maskA |= 1L << u;
                sum += error(a, raysA[u]);
            }
            if (v >= 0) {
                maskB |= 1L << v;
                sum += error(b, raysB[v]);
            }
            if (u >= 0 && v >= 0) shared++;
        }
        int observations = Long.bitCount(maskA) + Long.bitCount(maskB);
        if (shared < 1 || Math.min(Long.bitCount(maskA),Long.bitCount(maskB))<2 || observations < 8) return null;
        return new Fit(center, rot, shared, Math.sqrt(sum/observations), maskA, maskB);
    }

    // Linearize ray x (center + offset - camera) = 0 with a small-angle rotation increment.
    private void addRay(Vec v, Vec offset, Vec ray) {
        Vec residual = ray.cross(v);
        double dot = ray.dot(offset);
        addRow(0, -ray.z, ray.y, dot-offset.x*ray.x, -offset.x*ray.y, -offset.x*ray.z, -residual.x);
        addRow(ray.z, 0, -ray.x, -offset.y*ray.x, dot-offset.y*ray.y, -offset.y*ray.z, -residual.y);
        addRow(-ray.y, ray.x, 0, -offset.z*ray.x, -offset.z*ray.y, dot-offset.z*ray.z, -residual.z);
    }

    private void addRow(double a, double b, double c, double d, double e, double f, double target) {
        row[0]=a; row[1]=b; row[2]=c; row[3]=d; row[4]=e; row[5]=f; row[6]=target;
        for (int i=0; i<6; i++) for (int j=0; j<7; j++) normal[i][j]+=row[i]*row[j];
    }

    private boolean solve(Vec center) {
        for (int i=0; i<6; i++) {
            java.util.Arrays.fill(normal[i], 0);
            normal[i][i] = i<3 ? 1e-6 : 0.001;
        }
        for (int i=0; i<16; i++) {
            Vec p = center.plus(offsets[i]);
            if (idsA[i]>=0) addRay(p.minus(first.origin), offsets[i], raysA[idsA[i]]);
            if (idsB[i]>=0) addRay(p.minus(second.origin), offsets[i], raysB[idsB[i]]);
        }
        // Damped normal matrix is positive definite.
        for (int i=0; i<6; i++) {
            double pivot = normal[i][i];
            if (!(pivot>1e-9)) return false;
            for (int j=i; j<=6; j++) normal[i][j]/=pivot;
            for (int k=0; k<6; k++) {
                if (k==i) continue;
                double w = normal[k][i];
                for (int j=i; j<=6; j++) normal[k][j]-=w*normal[i][j];
            }
        }
        return true;
    }

    // This window bounds the search seed only. OpticalHands still expires output at 130 ms.
    private static final long MAX_SEED_AGE_NS = 220_000_000L;

    private Fit follow(Model model, Fit other, long ns, int na, int nb) {
        Fit old = model.previous;
        long gap = ns - model.previousNs;
        if (old == null || gap <= 0 || gap > MAX_SEED_AGE_NS) return null;
        double maxStep = Math.min(.12, .018 + gap * 2.8e-9);
        Rotation rot = old.rotation;
        for (int l=0; l<16; l++) offsets[l] = model.leds[l].rotate(rot);
        double high = 0;
        Vec center = null;
        for (int k=0; k<size; k++) {
            Match m = pairs[k];
            if (other!=null && ((other.leftMask & (1L<<m.left))!=0 ||
                    (other.rightMask & (1L<<m.right))!=0)) continue;
            if (m.point.minus(old.center).length() > maxStep + .07) continue;
            for (Vec offset : offsets) {
                Vec guess = m.point.minus(offset);
                double change = guess.minus(old.center).length();
                if (change > maxStep || other!=null && guess.minus(other.center).length()<.09) continue;
                Fit f = match(guess,rot,na,nb,25,other);
                if (f==null) continue;
                double value = Long.bitCount(f.leftMask)+Long.bitCount(f.rightMask)+f.count-f.rms-change*12;
                if (value > high) { high = value; center = guess; }
            }
        }
        if (center == null) return null;
        for (int pass=0; pass<3; pass++) {
            if (match(center, rot, na, nb, pass==0 ? 25 : 12, other)==null || !solve(center)) return null;
            center = center.plus(new Vec(normal[0][6],normal[1][6],normal[2][6]));
            rot = Rotation.fromVector(normal[3][6],normal[4][6],normal[5][6]).multiply(rot).normalized();
            for (int l=0; l<16; l++) offsets[l] = model.leds[l].rotate(rot);
        }
        if (!worn(rot) || rot.errorDegrees(old.rotation)>18 || center.minus(old.center).length()>maxStep ||
                other!=null && center.minus(other.center).length()<.09) return null;
        Fit fit = match(center,rot,na,nb,14,other);
        // A single shared LED leaves more room for a false depth association.
        // Keep the residual close to the acquisition threshold in that case.
        if (fit == null || !consistent(model,fit.center) || fit.rms > (fit.count == 1 ? 1.75 : 2.1) ||
                Math.max(Long.bitCount(fit.leftMask),Long.bitCount(fit.rightMask))<6) return null;
        return fit;
    }

    // Mirrored rings may both pass the geometric fit. Check every candidate before
    // choosing the best one, so a false match cannot hide a valid, nearby alternative.
    private boolean consistent(Model model, Vec center) {
        Model other = model == left ? right : left;
        Vec own = model.previous == null ? null : model.previous.center;
        Vec peer = other.previous == null ? null : other.previous.center;
        return plausible(center, own, lastFrameNs-model.previousNs, peer, lastFrameNs-other.previousNs);
    }

    static boolean plausible(Vec center, Vec own, long ownAge, Vec peer, long peerAge) {
        double step = own == null ? Double.POSITIVE_INFINITY : center.minus(own).length();
        if (own != null && ownAge <= MAX_SEED_AGE_NS && step > .022 + 3.5e-9*ownAge)
            return false;
        // Reserve the recently observed ring, independent of which side of the image it is on.
        // Release it after a short gap so crossing and reacquisition remain possible.
        if (peer != null && peerAge <= 130_000_000L && center.minus(peer).length() < .065 &&
                (own == null || ownAge > MAX_SEED_AGE_NS || step > .08)) return false;
        return true;
    }

    private static void remember(Model model, Fit fit, long ns) {
        if (fit != null) {
            model.previous = fit;
            model.previousNs = ns;
        }
    }

    private long lastFrameNs = Long.MIN_VALUE;

    Pair detect(byte[] imageA, byte[] imageB, long ns) {
        if (ns <= lastFrameNs) return new Pair(null, null);
        lastFrameNs = ns;
        left.best=right.best=null;
        int na=spots(first,imageA,raysA), nb=spots(second,imageB,raysB);
        if(na<2 || nb<2 || !triangulate(na,nb)) return new Pair(null,null);
        int budget=500;
        outer: for(int i=0;i<size;i++) for(int j=0;j<i;j++) {
            double a=distances[i][j];
            if(a<.045 || a>.116) continue;
            for(int k=0;k<size;k++) {
                double b=distances[i][k], c=distances[j][k];
                if(b>a || c>a || Math.min(b,c)<.018 || b+c<a+.007) continue;
                if(--budget<0) break outer;
                int u=b<c?i:j, v=b<c?j:i;
                tryTriangle(left,u,v,k);
                tryTriangle(right,u,v,k);
            }
        }
        Fit a=left.best,b=right.best;
        if(a!=null && b!=null && ((a.leftMask&b.leftMask)!=0 || (a.rightMask&b.rightMask)!=0 ||
                a.center.minus(b.center).length()<0.09)) {
            if(a.count>b.count || (a.count==b.count && a.rms+0.35<b.rms)) b=null;
            else if(b.count>a.count || b.rms+0.35<a.rms) a=null;
            else a=b=null;
        }
        // No previous pose, extrapolation, or partially visible matches in plane calibration.
        if (onPlane) return new Pair(a==null ? null : refine(left), b==null ? null : refine(right));
        if (a == null) a = follow(left, b, ns, na, nb);
        if (b == null) b = follow(right, a, ns, na, nb);
        // Retain the original seed for follow(), which searches from the triangle rotation.
        remember(left,a,ns);
        remember(right,b,ns);
        Fit outA = a == left.best ? refine(left) : a;
        Fit outB = b == right.best ? refine(right) : b;
        if (outA != null && outB != null && outA.center.minus(outB.center).length() < .09)
            return new Pair(a,b);
        return new Pair(outA,outB);
    }
}
