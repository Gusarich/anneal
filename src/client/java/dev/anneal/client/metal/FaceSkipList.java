package dev.anneal.client.metal;

/** One built list for a {@link FaceSkipMesh} and the exact region of eye positions and
 * projection parameters in which every omitted quad is provably culled by the GPU.
 *
 * <p>All coordinates are world blocks (double). The list may be used for a frame only if
 * {@link #admits} holds; otherwise the caller draws the complete original range. A list that
 * omits nothing has {@code omitted==0}, carries no GPU allocation and means "draw the
 * original"; it only suppresses rebuild requests while it stays admissible. */
final class FaceSkipList {
    final long epoch;
    /** Section origin the bounds were computed for. */
    final int originX,originY,originZ;
    final int indexCount,omitted;
    /** Eye at build and the half-size of the box in which the margins' distance bounds hold. */
    final double eyeX,eyeY,eyeZ,radius;
    /** Omitted +axis faces need eye < hi; omitted -axis faces need eye > lo. */
    final double loX,hiX,loY,hiY,loZ,hiZ;
    /** Omitted general triangles stay culled while |eye - eye0| < generalSlack. */
    final double generalSlack;
    /** Projection parameters the margins assumed: actual focal length must stay >= focal,
     * actual frustum corner tangent must stay <= cornerTangent, pixel error bound unchanged. */
    final double focal,cornerTangent,epsilonPx;

    FaceSkipList(long epoch,int originX,int originY,int originZ,int indexCount,int omitted,double eyeX,double eyeY,double eyeZ,double radius,
                 double loX,double hiX,double loY,double hiY,double loZ,double hiZ,double generalSlack,
                 double focal,double cornerTangent,double epsilonPx){
        this.epoch=epoch;this.originX=originX;this.originY=originY;this.originZ=originZ;
        this.indexCount=indexCount;this.omitted=omitted;
        this.eyeX=eyeX;this.eyeY=eyeY;this.eyeZ=eyeZ;this.radius=radius;
        this.loX=loX;this.hiX=hiX;this.loY=loY;this.hiY=hiY;this.loZ=loZ;this.hiZ=hiZ;this.generalSlack=generalSlack;
        this.focal=focal;this.cornerTangent=cornerTangent;this.epsilonPx=epsilonPx;
    }

    /** A list over the same admissible region that omits nothing (draw the original range): used when a built
     * list could not be stored, so the mesh does not rebuild until the eye leaves this list's box. */
    FaceSkipList keepingAll(int quads){
        return new FaceSkipList(epoch,originX,originY,originZ,quads*6,0,eyeX,eyeY,eyeZ,radius,
            Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,focal,cornerTangent,epsilonPx);
    }

    /** Pure admissibility test; see the class comment. Strict inequalities throughout. */
    boolean admits(long epoch,int originX,int originY,int originZ,double ex,double ey,double ez,double focal,double cornerTangent,double epsilonPx){
        if(epoch!=this.epoch||originX!=this.originX||originY!=this.originY||originZ!=this.originZ)return false;
        // The build assumed a focal length no larger, a frustum no narrower and an error bound no
        // smaller than now: margins only grow under those changes, so they stay sufficient.
        if(!(focal>=this.focal)||!(cornerTangent<=this.cornerTangent)||!(epsilonPx<=this.epsilonPx))return false;
        double dx=ex-eyeX,dy=ey-eyeY,dz=ez-eyeZ;
        if(!(Math.abs(dx)<=radius&&Math.abs(dy)<=radius&&Math.abs(dz)<=radius))return false;
        if(!(ex<hiX&&ex>loX&&ey<hiY&&ey>loY&&ez<hiZ&&ez>loZ))return false;
        if(generalSlack!=Double.POSITIVE_INFINITY&&!(dx*dx+dy*dy+dz*dz<generalSlack*generalSlack))return false;
        return true;
    }
}
