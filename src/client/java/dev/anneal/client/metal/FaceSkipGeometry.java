package dev.anneal.client.metal;

import org.joml.Matrix4d;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

/** Pure CPU geometry for order-preserving back-face omission ("face_skip").
 *
 * <h2>Why order is preserved</h2>
 * SOLID/CUTOUT terrain draws with depth test GREATER_THAN_OR_EQUAL and depth writes, so on an
 * exact depth tie the later fragment wins. Regrouping a section's quads by facing (Sodium's
 * directional buckets) changes the relative order of front-facing quads from different facings
 * and can therefore change tie pixels where such quads touch (leaf interior faces sharing an
 * edge on the same side, T-junctions, vertex contacts). A list built here is instead the
 * original sequential QUADS index stream with whole quads removed: the surviving triangles keep
 * their order, vertices, base vertex and instance, and every removed triangle is one the GPU's
 * back-face cull discards anyway. The per-pixel fragment sequence is therefore unchanged.
 *
 * <h2>Why removed triangles are culled</h2>
 * A triangle with unit normal n (winding (v1-v0)x(v2-v0), outward for vanilla faces: FaceInfo UP
 * gives +Y) is front-facing iff (E-v0).n &gt; 0 when the clip transform's XYW block has negative
 * determinant (the vanilla perspective; checked per frame). It is removed only if the eye E is
 * behind its plane by h &gt; m. The GPU decides facing from vertex positions that may differ from
 * the exact projection by at most eps pixels (sub-pixel snapping + float transform error). The
 * exact window-space area A and perimeter P satisfy, for any triangle with a visible part,
 * A &gt;= f^2 h S / (Dmax^3 cos^3 amin) and P &lt;= f L / (Dmin cos^2 amax), so A &gt; eps P + 2 eps^2
 * whenever h &gt; eps C tau Dmax^3/(f Dmin) + 2 eps^2 Dmax^3/(f^2 S), with tau = L/S, f the smaller
 * focal length in pixels and C = 1/(cos b - t sin b)^2 bounding cos^3 amin / cos^2 amax for a
 * triangle of angular extent b whose nearest point is inside a frustum of corner tangent t.
 * Sections must also lie wholly at view depth &gt;= {@link #W_MIN}, so no omitted triangle is
 * near-clipped. Constants are deliberately conservative; see {@link #EPSILON_PX}.
 */
final class FaceSkipGeometry {
    private FaceSkipGeometry(){}
    static final int VERTEX_BYTES=28;
    static final byte NEVER=0,POS_X=1,NEG_X=2,POS_Y=3,NEG_Y=4,POS_Z=5,NEG_Z=6,GENERAL=7;
    /** Shape classes: perimeter/area and 1/area caps of both triangles (block units). */
    static final double[] TAU_CAP={8,64},INV_AREA_CAP={8,512};
    /** Pixel bound on the GPU's vertex position error used for facing: 1/512 for rounding to an
     * 8-bit sub-pixel grid plus 1/512 for float32 transform error (CPU emulation of the terrain
     * vertex shader measures &lt;= 1e-3 px up to 125 degree FOV). Apple does not document the
     * sub-pixel precision; the retained bound is 1/256 pixel. */
    static final double EPSILON_PX=1.0/256;
    /** Eye position uncertainty in blocks (float camera offset, matrix inversion). */
    static final double M_ABS=1e-3;
    /** No omission when the section bounds come closer than this to the eye. */
    static final double DMIN_ABS=2;
    /** Required view depth of the whole section bounds, blocks. */
    static final double W_MIN=1;
    /** Build-time extra distance behind a plane, so a list survives small eye motion. */
    static final double SLACK=0.25;
    /** Build-time pessimism for projection changes (sprint FOV, resize). */
    static final double FOCAL_SLACK=0.8,CORNER_SLACK=1.25;

    // ---------------------------------------------------------------------------------------
    // Classification (worker thread, at section compile)

    /** Classifies {@code vertexCount} BLOCK vertices at {@code address} (positions are the first
     * three little-endian floats of each 28-byte vertex). Returns null if nothing is omittable. */
    static FaceSkipMesh classify(long address,int vertexCount){
        if(vertexCount<=0||(vertexCount&3)!=0)return null;
        int quads=vertexCount>>2;
        byte[] kind=new byte[quads];float[] plane=new float[quads];
        float[] general=new float[64];int generalCount=0;
        float minX=Float.POSITIVE_INFINITY,minY=minX,minZ=minX,maxX=Float.NEGATIVE_INFINITY,maxY=maxX,maxZ=maxX,maxEdge=0;
        int omittable=0;
        float[] p=new float[12];double[] tri=new double[10];
        for(int q=0;q<quads;q++){
            long base=address+(long)q*4*VERTEX_BYTES;
            for(int v=0;v<4;v++){
                long at=base+(long)v*VERTEX_BYTES;
                p[v*3]=MemoryUtil.memGetFloat(at);p[v*3+1]=MemoryUtil.memGetFloat(at+4);p[v*3+2]=MemoryUtil.memGetFloat(at+8);
            }
            int k=classifyQuad(p,tri);
            if(k==NEVER){kind[q]=NEVER;continue;}
            int shape=(int)tri[9];
            if(k==GENERAL){
                if(generalCount*8+8>general.length)general=java.util.Arrays.copyOf(general,general.length*2);
                for(int i=0;i<8;i++)general[generalCount*8+i]=(float)tri[i];
                plane[q]=generalCount++;
            }else plane[q]=(float)tri[0];
            kind[q]=(byte)(k|shape<<3);omittable++;
            for(int v=0;v<4;v++){
                float x=p[v*3],y=p[v*3+1],z=p[v*3+2];
                minX=Math.min(minX,x);minY=Math.min(minY,y);minZ=Math.min(minZ,z);
                maxX=Math.max(maxX,x);maxY=Math.max(maxY,y);maxZ=Math.max(maxZ,z);
            }
            maxEdge=Math.max(maxEdge,(float)Math.nextUp((float)tri[8]));
        }
        if(omittable==0)return null;
        return new FaceSkipMesh(quads,kind,plane,java.util.Arrays.copyOf(general,generalCount*8),minX,minY,minZ,maxX,maxY,maxZ,maxEdge,omittable);
    }

    /** Classifies one quad (12 floats). Output in {@code out}: axis kinds put the plane in out[0];
     * GENERAL puts triangle A (nx,ny,nz,d) and B (nx,ny,nz,d) in out[0..7]. out[8] = longest edge,
     * out[9] = shape class. Returns NEVER, an axis kind or GENERAL. */
    static int classifyQuad(float[] p,double[] out){
        for(float f:p)if(!Float.isFinite(f))return NEVER;
        // Triangle A = (v0,v1,v2), triangle B = (v2,v3,v0): the sequential QUADS pattern.
        double ax=p[3]-p[0],ay=p[4]-p[1],az=p[5]-p[2],bx=p[6]-p[0],by=p[7]-p[1],bz=p[8]-p[2];
        double cx=p[9]-p[6],cy=p[10]-p[7],cz=p[11]-p[8],dx=p[0]-p[6],dy=p[1]-p[7],dz=p[2]-p[8];
        double nAx=ay*bz-az*by,nAy=az*bx-ax*bz,nAz=ax*by-ay*bx;
        double nBx=cy*dz-cz*dy,nBy=cz*dx-cx*dz,nBz=cx*dy-cy*dx;
        double lenA=Math.sqrt(nAx*nAx+nAy*nAy+nAz*nAz),lenB=Math.sqrt(nBx*nBx+nBy*nBy+nBz*nBz);
        if(!(lenA>0)||!(lenB>0))return NEVER;
        double sA=lenA/2,sB=lenB/2;
        double e01=Math.sqrt(ax*ax+ay*ay+az*az),e02=Math.sqrt(bx*bx+by*by+bz*bz);
        double e12=dist(p,1,2),e23=Math.sqrt(cx*cx+cy*cy+cz*cz),e30=dist(p,3,0);
        double tau=Math.max((e01+e12+e02)/sA,(e23+e30+e02)/sB),invArea=Math.max(1/sA,1/sB);
        int shape;
        if(tau<=TAU_CAP[0]&&invArea<=INV_AREA_CAP[0])shape=0;
        else if(tau<=TAU_CAP[1]&&invArea<=INV_AREA_CAP[1])shape=1;
        else return NEVER;
        out[8]=Math.max(Math.max(Math.max(e01,e02),Math.max(e12,e23)),e30);out[9]=shape;
        // Axis kinds: all four coordinates bit-identical, so both normals are exactly axial.
        int axis=-1;
        if(same(p,0))axis=0;else if(same(p,1))axis=1;else if(same(p,2))axis=2;
        if(axis>=0){
            double a=axis==0?nAx:axis==1?nAy:nAz,b=axis==0?nBx:axis==1?nBy:nBz;
            if(a>0&&b>0){out[0]=p[axis];return POS_X+axis*2;}
            if(a<0&&b<0){out[0]=p[axis];return NEG_X+axis*2;}
            return NEVER; // bow-tie: the two triangles face opposite ways
        }
        nAx/=lenA;nAy/=lenA;nAz/=lenA;nBx/=lenB;nBy/=lenB;nBz/=lenB;
        out[0]=nAx;out[1]=nAy;out[2]=nAz;out[3]=nAx*p[0]+nAy*p[1]+nAz*p[2];
        out[4]=nBx;out[5]=nBy;out[6]=nBz;out[7]=nBx*p[6]+nBy*p[7]+nBz*p[8];
        return GENERAL;
    }
    private static boolean same(float[] p,int c){
        int bits=Float.floatToRawIntBits(p[c]);
        return bits==Float.floatToRawIntBits(p[3+c])&&bits==Float.floatToRawIntBits(p[6+c])&&bits==Float.floatToRawIntBits(p[9+c]);
    }
    private static double dist(float[] p,int a,int b){
        double x=(double)p[a*3]-p[b*3],y=(double)p[a*3+1]-p[b*3+1],z=(double)p[a*3+2]-p[b*3+2];return Math.sqrt(x*x+y*y+z*z);
    }

    // ---------------------------------------------------------------------------------------
    // Projection parameters (render thread, per frame)

    /** Frame-wide facing context. All fields in world blocks / pixels. */
    record View(double eyeX,double eyeY,double eyeZ,double forwardX,double forwardY,double forwardZ,
                double focal,double cornerTangent) {}

    /** Derives the effective eye of the actual terrain clip transform {@code projection*view}
     * (camera-relative), checks that the projection is the vanilla perspective times a rigid
     * transform (view bob, hurt tilt), and returns null when any assumption fails.
     * {@code rawProjection} is the camera's perspective before bob/hurt/spin. */
    static View view(Matrix4fc projection,Matrix4fc rawProjection,Matrix4fc modelView,
                     double cameraX,double cameraY,double cameraZ,int width,int height){
        if(width<=0||height<=0)return null;
        double m00=rawProjection.m00(),m11=rawProjection.m11();
        if(!(m00>0&&m11>0&&Double.isFinite(m00)&&Double.isFinite(m11)))return null;
        // Symmetric GL-style perspective: only m00,m11,m22,m32 (col,row) and m23=-1 non-zero.
        double[] zeros={rawProjection.m01(),rawProjection.m02(),rawProjection.m03(),rawProjection.m10(),rawProjection.m12(),
            rawProjection.m13(),rawProjection.m20(),rawProjection.m21(),rawProjection.m30(),rawProjection.m31(),rawProjection.m33()};
        for(double z:zeros)if(Math.abs(z)>1e-6)return null;
        if(Math.abs(rawProjection.m23()+1)>1e-6)return null;
        var raw=new Matrix4d(rawProjection);
        var bob=new Matrix4d(raw).invert().mul(new Matrix4d(projection));
        if(!rigid(bob))return null;
        var clip=new Matrix4d(projection).mul(new Matrix4d(modelView));
        // Rows 0,1,3 (x,y,w) of clip; JOML mCR is column C, row R.
        double a00=clip.m00(),a01=clip.m10(),a02=clip.m20(),t0=clip.m30();
        double a10=clip.m01(),a11=clip.m11(),a12=clip.m21(),t1=clip.m31();
        double a20=clip.m03(),a21=clip.m13(),a22=clip.m23(),t2=clip.m33();
        double det=a00*(a11*a22-a12*a21)-a01*(a10*a22-a12*a20)+a02*(a10*a21-a11*a20);
        // Vanilla orientation (front faces wind toward the eye) has det < 0; see class comment.
        double scale=Math.abs(a00)+Math.abs(a11)+Math.abs(a22);
        if(!(det<0)||!(Math.abs(det)>1e-9*scale*scale*scale))return null;
        double r0=-t0,r1=-t1,r2=-t2;
        double ex=(r0*(a11*a22-a12*a21)-a01*(r1*a22-a12*r2)+a02*(r1*a21-a11*r2))/det;
        double ey=(a00*(r1*a22-a12*r2)-r0*(a10*a22-a12*a20)+a02*(a10*r2-r1*a20))/det;
        double ez=(a00*(a11*r2-r1*a21)-a01*(a10*r2-r1*a20)+r0*(a10*a21-a11*a20))/det;
        double wl=Math.sqrt(a20*a20+a21*a21+a22*a22);
        if(!(Math.abs(wl-1)<1e-4)||!Double.isFinite(ex+ey+ez))return null;
        double focal=Math.min(m00*width/2,m11*height/2);
        double corner=Math.sqrt(1/(m00*m00)+1/(m11*m11));
        return new View(cameraX+ex,cameraY+ey,cameraZ+ez,a20/wl,a21/wl,a22/wl,focal,corner);
    }
    private static boolean rigid(Matrix4d m){
        if(Math.abs(m.m03())>1e-6||Math.abs(m.m13())>1e-6||Math.abs(m.m23())>1e-6||Math.abs(m.m33()-1)>1e-6)return false;
        double[][] r={{m.m00(),m.m10(),m.m20()},{m.m01(),m.m11(),m.m21()},{m.m02(),m.m12(),m.m22()}};
        for(int i=0;i<3;i++)for(int j=0;j<3;j++){
            double dot=r[0][i]*r[0][j]+r[1][i]*r[1][j]+r[2][i]*r[2][j];
            if(Math.abs(dot-(i==j?1:0))>1e-4)return false;
        }
        double det=r[0][0]*(r[1][1]*r[2][2]-r[1][2]*r[2][1])-r[0][1]*(r[1][0]*r[2][2]-r[1][2]*r[2][0])+r[0][2]*(r[1][0]*r[2][1]-r[1][1]*r[2][0]);
        return det>0;
    }

    /** Minimum view depth over the world-space box of {@code mesh} at {@code origin}. */
    static double minDepth(View v,FaceSkipMesh mesh,int ox,int oy,int oz){
        double fx=v.forwardX(),fy=v.forwardY(),fz=v.forwardZ();
        double x=(fx>=0?ox+(double)mesh.minX:ox+(double)mesh.maxX)-v.eyeX();
        double y=(fy>=0?oy+(double)mesh.minY:oy+(double)mesh.maxY)-v.eyeY();
        double z=(fz>=0?oz+(double)mesh.minZ:oz+(double)mesh.maxZ)-v.eyeZ();
        return fx*x+fy*y+fz*z;
    }

    // ---------------------------------------------------------------------------------------
    // Margins and list construction (render thread, budgeted)

    /** Per-shape-class margins (blocks) valid for every eye within {@code radius} (per axis) of
     * the local eye ({@code ex,ey,ez} relative to the section origin). Returns false when this
     * section must not omit anything for that region. */
    static boolean margins(FaceSkipMesh mesh,double ex,double ey,double ez,double radius,
                           double focal,double cornerTangent,double epsilonPx,double[] out){
        double dmin=boxDistance(ex,ey,ez,mesh.minX,mesh.minY,mesh.minZ,mesh.maxX,mesh.maxY,mesh.maxZ,false);
        double dmax=boxDistance(ex,ey,ez,mesh.minX,mesh.minY,mesh.minZ,mesh.maxX,mesh.maxY,mesh.maxZ,true);
        double reach=radius*1.7320508075688774*(1+1e-12);
        double near=dmin-reach,far=dmax+reach;
        if(!(near>=DMIN_ABS)||!(focal>0)||!(cornerTangent>0))return false;
        if(!(mesh.maxEdge<=near))return false;
        double beta=1.05*mesh.maxEdge/near;
        double den=Math.cos(beta)-cornerTangent*Math.sin(beta);
        if(!(den>=0.25))return false;
        double c=1/(den*den),far3=far*far*far;
        double g1=epsilonPx*c*far3/(focal*near),g2=2*epsilonPx*epsilonPx*far3/(focal*focal);
        for(int k=0;k<out.length;k++)out[k]=M_ABS+g1*TAU_CAP[k]+g2*INV_AREA_CAP[k];
        return Double.isFinite(out[out.length-1]);
    }
    static double boxDistance(double x,double y,double z,double minX,double minY,double minZ,double maxX,double maxY,double maxZ,boolean farthest){
        double dx,dy,dz;
        if(farthest){dx=Math.max(Math.abs(x-minX),Math.abs(x-maxX));dy=Math.max(Math.abs(y-minY),Math.abs(y-maxY));dz=Math.max(Math.abs(z-minZ),Math.abs(z-maxZ));}
        else{dx=Math.max(0,Math.max(minX-x,x-maxX));dy=Math.max(0,Math.max(minY-y,y-maxY));dz=Math.max(0,Math.max(minZ-z,z-maxZ));}
        return Math.sqrt(dx*dx+dy*dy+dz*dz);
    }

    /** Result of one list build, in section-local coordinates. */
    static final class Built {
        int indexCount,omitted;
        double loX,hiX,loY,hiY,loZ,hiZ,generalSlack;
        void reset(){indexCount=0;omitted=0;loX=loY=loZ=Double.NEGATIVE_INFINITY;hiX=hiY=hiZ=Double.POSITIVE_INFINITY;generalSlack=Double.POSITIVE_INFINITY;}
    }

    /** Writes the original sequential QUADS indices of every kept quad, in original order, to
     * {@code address} (or only counts when address==0). A quad is omitted only if, at the local
     * eye, both of its triangles are behind their planes by more than margin+slack. Records the
     * exact validity bounds of the omitted set. */
    static void build(FaceSkipMesh mesh,double ex,double ey,double ez,double[] margin,double slack,long address,Built out){
        out.reset();
        long at=address;
        byte[] kind=mesh.kind;float[] plane=mesh.plane,general=mesh.general;
        for(int q=0;q<mesh.quads;q++){
            int k=kind[q];int type=k&7;
            boolean omit=false;
            if(type!=NEVER){
                double m=margin[k>>3];
                switch(type){
                    case POS_X->{double c=plane[q];if(c-ex>m+slack){omit=true;out.hiX=Math.min(out.hiX,c-m);}}
                    case NEG_X->{double c=plane[q];if(ex-c>m+slack){omit=true;out.loX=Math.max(out.loX,c+m);}}
                    case POS_Y->{double c=plane[q];if(c-ey>m+slack){omit=true;out.hiY=Math.min(out.hiY,c-m);}}
                    case NEG_Y->{double c=plane[q];if(ey-c>m+slack){omit=true;out.loY=Math.max(out.loY,c+m);}}
                    case POS_Z->{double c=plane[q];if(c-ez>m+slack){omit=true;out.hiZ=Math.min(out.hiZ,c-m);}}
                    case NEG_Z->{double c=plane[q];if(ez-c>m+slack){omit=true;out.loZ=Math.max(out.loZ,c+m);}}
                    default->{
                        int g=(int)plane[q]*8;
                        double hA=general[g+3]-(general[g]*ex+general[g+1]*ey+general[g+2]*ez);
                        double hB=general[g+7]-(general[g+4]*ex+general[g+5]*ey+general[g+6]*ez);
                        double h=Math.min(hA,hB);
                        if(h>m+slack){omit=true;out.generalSlack=Math.min(out.generalSlack,h-m);}
                    }
                }
            }
            if(omit){out.omitted++;continue;}
            if(address!=0)at=FaceSkipMesh.putQuad(at,q);
            out.indexCount+=6;
        }
    }

    /** Box half-size for a list built at local eye distance {@code dmin}: about 1/16 of the distance. */
    static double radius(double dmin){return Math.max(0.5,Math.min(16,dmin/16));}
}
