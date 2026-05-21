import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.extra.noise.uniform
import org.openrndr.extra.parameters.DoubleParameter
import org.openrndr.extra.shapes.ordering.hilbertOrder
import org.openrndr.internal.Driver
import org.openrndr.math.IntVector3
import org.openrndr.math.IntVector4
import org.openrndr.math.Vector2
import org.openrndr.math.Vector4
import org.openrndr.math.map
import org.openrndr.math.smoothstep
import org.openrndr.shape.Circle
import org.openrndr.shape.Rectangle
import java.lang.Math.pow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.random.Random


class Particle(var position: Vector2, var velocity: Vector2, var color: ColorRGBa, var radius: Double, var type: Int) {
}

class Attractor(var position: Vector2, var type: Int) {

}

class TypedStippler(val drawer: Drawer, val sourceParticles: List<Particle>) : Filter1to1(null) {
    var radiusThreshold = 0.0
    var useSampleColor = false
    var fill: ColorRGBa? = ColorRGBa.WHITE
    var stroke: ColorRGBa? = null

    val maxParticles = sourceParticles.size
    val spacing = 10.0

    val maxAttractors = 8
    var attractors = emptyList<Attractor>()

    var scaler = { index: Int, x: Double, y: Double, radius: Double ->
        radius
    }


    @DoubleParameter("exponent", 0.1, 10.0)
    var exponent = 1.0

    var sourceCopy: ColorBuffer? = null

    val particleFormat = shaderStorageFormat {
        primitive("positions", BufferPrimitiveType.VECTOR4_FLOAT32, maxParticles)
        primitive("oldPositions", BufferPrimitiveType.VECTOR4_FLOAT32, maxParticles)
        primitive("sums", BufferPrimitiveType.VECTOR4_INT32, maxParticles)
        primitive("colorSums", BufferPrimitiveType.VECTOR4_INT32, maxParticles)
        primitive("types", BufferPrimitiveType.INT32, maxParticles)
    }

    val attractorFormat = shaderStorageFormat {
        primitive("positions", BufferPrimitiveType.VECTOR2_FLOAT32, maxAttractors)
        primitive("types", BufferPrimitiveType.INT32, maxAttractors)
        primitive("count", BufferPrimitiveType.INT32)
    }
    val attractorStorage = shaderStorageBuffer(attractorFormat)
    val attractorBuffer = ByteBuffer.allocateDirect(attractorFormat.size).order(ByteOrder.nativeOrder())

    val particles = List(2) { shaderStorageBuffer(particleFormat) }

    val particleBuffer = ByteBuffer.allocateDirect(particleFormat.size).apply {
        order(ByteOrder.nativeOrder())
    }

    val hashGrid = shaderStorageBuffer(shaderStorageFormat {
        primitive("cellStart", BufferPrimitiveType.INT32, 2 * maxParticles + 1)
        primitive("cellEntries", BufferPrimitiveType.INT32, maxParticles)
    })


    val clearGrid = computeStyle {
        computeTransform = """
                    for (int i = 0; i < ${maxParticles * 2 + 1}; ++i) {
                        b_hashGrid.cellStart[i] = 0;
                    }
                    for (int i = 0; i < ${maxParticles}; ++i) {
                        b_hashGrid.cellEntries[i] = 0;
                    }
                """
        buffer("hashGrid", hashGrid)
        workGroupSize = IntVector3(1, 1, 1)
    }

    val hashCoords = """int hashCoords(ivec3 p) {
                        int h = (p.x * 92837111) ^ (p.y * 689287499) ^ (p.z * 283923481);
                        return abs(h) % ${maxParticles * 2};
                    }"""

    val intCoords = """ivec3 intCoords(vec3 p) {
                        return ivec3(floor(p / p_spacing));
                    }"""

    val hashPos = """int hashPos(vec3 p) {
                        return hashCoords(intCoords(p));
                    }"""

    val query = """shared int querySize;
                    shared int queryIds[128];
                    
                    
                    void query(vec3 p, float maxDist) {
                        querySize = 0;
                        vec3 md = vec3(maxDist);
                        ivec3 i0 = intCoords(p - md);
                        ivec3 i1 = intCoords(p + md); 
                      //  for (int z = i0.z; z <= i1.z; ++z) {
                      int z = 0;
                            for (int y = i0.y; y <= i1.y; ++y) {
                                for (int x = i0.x; x <= i1.x; ++x) {
                                    int h = hashCoords(ivec3(x, y, z));
                                    int start = b_hashGrid.cellStart[h];
                                    int end = b_hashGrid.cellStart[h + 1];
                                    for (int i = start; i < end; ++i) {
                                        queryIds[querySize] = b_hashGrid.cellEntries[i];
                                        querySize++;
                                    }
                                }
                            }
                       // }
                    }"""

    val countStart = computeStyle {
        computePreamble = """
                    $hashCoords
                    $intCoords
                    $hashPos
                """.trimIndent()

        computeTransform = """
                    for (int i = 0; i < $maxParticles; ++i) {
                        //int idx = int(gl_GlobalInvocationID);
                        int h = hashPos(b_particles.positions[i].xyz);
                        b_hashGrid.cellStart[h] += 1;
                    }
                    //atomicAdd(b_hashGrid.cellStart[h], 1);
                """

        parameter("spacing", spacing)
        buffer("particles", particles[0])
        buffer("hashGrid", hashGrid)
        workGroupSize = IntVector3(1, 1, 1)
    }

    private val fillIn = computeStyle {
        computePreamble = """
                    $hashCoords
                    $intCoords
                    $hashPos
                """.trimIndent()

        computeTransform = """
                    int start = 0;
                    for (int i = 0; i < ${maxParticles * 2}; ++i) {
                        start += b_hashGrid.cellStart[i];
                        b_hashGrid.cellStart[i] = start;
                    }
                    b_hashGrid.cellStart[${maxParticles * 2}] = start;
                    
                    for (int i = 0; i < ${maxParticles}; ++i) {
                        int h = hashPos(b_particles.positions[i].xyz);
                        b_hashGrid.cellStart[h] -= 1;
                        b_hashGrid.cellEntries[b_hashGrid.cellStart[h]] = i;
                    }
                """

        parameter("spacing", spacing)
        buffer("particles", particles[0])
        buffer("hashGrid", hashGrid)
        workGroupSize = IntVector3(1, 1, 1)
    }

    val resetSums = computeStyle {
        computeTransform = """
                    int idx = int(gl_GlobalInvocationID);
                    b_particles.sums[idx] = ivec4(0);
                    b_particles.colorSums[idx] = ivec4(0);                                      
                """.trimIndent()
        buffer("particles", particles[0])
        workGroupSize = IntVector3(1, 1, 1)
    }

    val sampleSums = computeStyle {

        computePreamble = """
                    $hashCoords
                    $intCoords
                    $hashPos
                    $query

                    float l1distance(vec3 a, vec3 b) {
                        float adx = abs(b.x - a.x);
                        float ady = abs(b.y - a.y);
                        return max(adx, ady);
                    }
                    
                    float fdistance(vec3 a, vec3 b) {
                        float dx = b.x - a.x;
                        float dy = b.y - a.y;
                        return sqrt(dx*dx+dy*dy);
                    }

                """.trimIndent()

        computeTransform = """
                    ivec2 lcoords = ivec2(gl_LocalInvocationID.xy);
                    ivec2 coords = ivec2(gl_GlobalInvocationID.xy);
                    vec3 pos = vec3(float(coords.x), float(coords.y), 0.0);
                    
                    
                    if (lcoords.x == 0 && lcoords.y == 0) {
                        querySize = 0;
                        query(pos, 20.0 + 16.0);
                    }
                    barrier();

                    ivec2 rcoords = coords;
                    rcoords.y = textureSize(p_image, 0).y - 1 - rcoords.y;
                    vec4 color = texelFetch(p_image, rcoords, 0);
                    int minArg = -1;
                    float minDist = 1E12;
                    for (int q = 0; q < querySize; ++q) {
                        vec3 otherPos = b_particles.positions[queryIds[q]].xyz;
                        float d = fdistance(pos, otherPos);
                        if (d < minDist) {
                            minArg = queryIds[q];
                            minDist = d;
                        }
                    }
                    if (minArg != -1) {
                        int weight = int(pow(color.r, p_exponent) * 255.0);
                        weight += 1;
                        atomicAdd(b_particles.sums[minArg].x, coords.x * weight);
                        atomicAdd(b_particles.sums[minArg].y, coords.y * weight);
                        atomicAdd(b_particles.sums[minArg].z, weight);
                        
                        
                        atomicAdd(b_particles.colorSums[minArg].r, int(color.r * 255.0));
                        atomicAdd(b_particles.colorSums[minArg].g, int(color.g * 255.0));
                        atomicAdd(b_particles.colorSums[minArg].b, int(color.b * 255.0));
                        atomicAdd(b_particles.colorSums[minArg].a, 255);
                    }
                                        
                """.trimIndent()
        buffer("particles", particles[0])
        buffer("hashGrid", hashGrid)
        parameter("spacing", spacing)
        parameter("exponent", exponent)
        workGroupSize = IntVector3(8, 8, 1)
    }

    val updateParticles = computeStyle {
        computePreamble = """
                    $hashCoords
                    $intCoords
                    $hashPos
                    $query
                    
                    
                    vec3 nextPos = vec3(0.0);
                    vec3 pos = vec3(0.0);
                    vec3 oldPos = vec3(0.0);
                    float radius = 0.0;                    
                    
                    void addForce(vec3 force) {
                        nextPos += force;    
                                                                                                                                              
                    }
                    void repel(vec3 otherPos, float otherRadius, float strength) {
                        vec3 diff = pos - otherPos;
                        float mag = dot(diff, diff);
                        float combinedRadius = radius + otherRadius;
                        float minDistance = combinedRadius * combinedRadius;
                        if (mag > 1E-6 && mag < minDistance) {
                            float magSqrt = 1.0 / sqrt(mag);
                            vec3 force = diff * magSqrt * strength;
                            addForce(force);
                        }
                    }
                    
                    void collideBall(vec3 otherPos, float otherRadius, float strength) {
                        vec3 diff = otherPos - pos;
                        float diffMag = dot(diff, diff);
                        float combinedRadius = (otherRadius + radius) * strength;
                        if (diffMag < combinedRadius * combinedRadius) {
                            diffMag = sqrt(diffMag);
                            float forceMag = (diffMag - combinedRadius) / diffMag * 0.5;
                            addForce(diff * forceMag * strength);                            
                        }
                    }
                    void constrain(float left, float top, float right, float bottom) {
                        float friction = 0.1;
                        vec3 v = (pos - oldPos) * friction;
                        
                        left += radius;
                        top += radius;
                        right -= radius;
                        bottom -= radius;
                        
                        if (pos.x > right) {
                            pos.x = right;
                            oldPos.x = pos.x + v.x;
                        } else if (pos.x < left) {
                            pos.x = left;
                            oldPos.x = pos.x + v.x;
                        }
                        
                        if (pos.y > bottom) {
                            pos.y = bottom;
                            oldPos.y = pos.y + v.y;
                        } else if (pos.y < top) {
                            pos.y = top;
                            oldPos.y = pos.y + v.y;
                        }
                    }
                    
                    void update(float dt) {
                        vec3 v = pos - oldPos;
                        float oglv = length(v);
                        vec3 vn = v;
                        if (oglv > 0.0) {
                            vn = normalize(vn);
                        }
                        vec3 vl = vn * min(10.0, length(v));
                        
                        float damping = 1.0;
                        oldPos = pos - vl * damping * (1.0 - dt);
                        pos = nextPos + vl * damping * dt;
                        nextPos = pos;
                    }

                """.trimIndent()

        computeTransform = """
                    int idx = int(gl_GlobalInvocationID);
                    if (idx >= ${maxParticles}) {
                        return;
                    }
                    
                    ivec4 sumWeight = b_particles.sums[idx];
                    float w = float(sumWeight.z);
                    vec3 np = b_particles.positions[idx].xyz;
                    if (w < 1.0) { 
                        w = 1.0; 
                    } else {
                    float cx = float(sumWeight.x) / w;
                    float cy = float(sumWeight.y) / w;
                    np = vec3(cx, cy, 0.0);
                    }
                    
                    
                    w -= 1.0;
                    w/= 255.0;
                    
                    pos = b_particles.positions[idx].xyz;
                    
                    nextPos = b_particles.positions[idx].xyz;
                    oldPos = b_particles.oldPositions[idx].xyz;
                    radius = sqrt(w) * 0.5;
                    vec3 p = b_particles.positions[idx].xyz;
                    query(p, p_spacing*2.0);
                    
                    
                    addForce( (np - pos) * 0.5);
                    

                    //b_newParticles.positions[idx] = b_particles.positions[idx];// + vec4(normalize(dcenter), 0.0) * 0.1;
                      for (int i = 0; i < b_attractors.count; ++i) {
                        if (b_particles.types[idx] == b_attractors.types[i]) {
                            vec3 d = vec3(b_attractors.positions[i].xy - b_particles.positions[idx].xy, 0.0);
                            if (length(d) > 200.0) {
                                addForce( normalize(d) * 1.0 );
                            }
                        } else {
                            vec3 d = vec3(b_attractors.positions[i].xy - b_particles.positions[idx].xy, 0.0);
                            if (length(d) < 500.0) {
                                addForce( normalize(d) * -5.0 );
                            }
                        }
                    }
                    
                    
                    bool intersects = false;
                    for (int q = 0; q < querySize; ++q) {
                        if (queryIds[q] == idx) continue;
                        vec3 otherPos = b_particles.positions[queryIds[q]].xyz;
                        float otherRadius = sqrt(b_particles.positions[queryIds[q]].w) * 0.5;
                        repel(otherPos, otherRadius + 10.0, 0.02);
                        collideBall(otherPos, otherRadius, 1.0);
                    }
                    //collideBall(vec3(vec2(640.0, 360.0), 0.0), 100.0, 1.0);
                    //constrain(100.0, 100.0, 640.0*2.0-100.0, 360.0*2.0-100.0);
                    update(0.2);
                
                    b_newParticles.positions[idx] = vec4(pos, 0.0);
                    b_newParticles.oldPositions[idx] = vec4(oldPos, 0.0);
                        if (intersects) {
                        b_newParticles.positions[idx].w = 1.0;
                    } else {
                        b_newParticles.positions[idx].w = 0.0;
                    }

                  
                  
                    //if (w > 0.0)
                    b_newParticles.positions[idx].w = w;
                    //b_newParticles.positions[idx] = vec4(cx, cy, 0.0, w);
                """.trimIndent()
        workGroupSize = IntVector3(64, 1, 1)

        parameter("spacing", spacing)
        buffer("particles", particles[0])
        buffer("newParticles", particles[1])
        buffer("hashGrid", hashGrid)
        buffer("attractors", attractorStorage)
    }


    var bi = 0

    override fun apply(source: Array<ColorBuffer>, target: Array<ColorBuffer>, clip: Rectangle?) {

        attractorStorage.put {
            for (i in 0 until maxAttractors) {
                val a = attractors.getOrNull(i)
                if (a != null) {
                    write(a.position)
                } else {
                    write(Vector2.ZERO)
                }
            }
            for (i in 0 until maxAttractors) {
                val a = attractors.getOrNull(i)
                if (a != null) {
                    write(a.type)
                } else {
                    write(-1)
                }
            }
            write(attractors.size)
        }


        if (sourceCopy?.isEquivalentTo(source[0], ignoreFormat = true, ignoreType = true) == false) {
            sourceCopy?.destroy()
            sourceCopy = null
        }


        if (sourceCopy == null) {
            sourceCopy = source[0].createEquivalent(format = ColorFormat.RGBa, type = ColorType.FLOAT32)

            val ebounds = Rectangle(0.0, 0.0, source[0].effectiveWidth.toDouble(), source[0].effectiveHeight.toDouble())
            val points = sourceParticles.map { it.position }

            for (i in 0 until 2) {
                particles[i].put {
                    for (point in points) {
                        write(point.xy00)
                        //write(Vector2(0.0, 0.0))
                    }
                    for (point in points) {
                        //write((point - Vector2(0.01, 0.01)).xy00)
                        write(Vector4.ZERO)
                    }
                    for (point in points) {
                        write(IntVector4.ONE)
                    }
                    for (point in points) {
                        write(IntVector4.ONE)
                    }

                    for (source in sourceParticles) {
                        write(source.type)
                    }
                }
            }
        }



        clearGrid.execute(1, 1, 1)
        countStart.buffer("particles", particles[bi.mod(2)])
        countStart.execute(1, 1, 1)
        fillIn.buffer("particles", particles[bi.mod(2)])
        fillIn.execute(1, 1, 1)


        resetSums.buffer("particles", particles[bi.mod(2)])
        resetSums.execute(maxParticles, 1, 1)

        Driver.instance.finish()

        sampleSums.buffer("particles", particles[bi.mod(2)])
        sampleSums.parameter("image", source[0])
        sampleSums.execute(source[0].effectiveWidth / 8, source[0].effectiveHeight / 8, 1)
        Driver.instance.finish()



        updateParticles.buffer("particles", particles[bi.mod(2)])
        updateParticles.buffer("newParticles", particles[(bi + 1).mod(2)])
        updateParticles.execute(ceil(maxParticles / 64.0).toInt(), 1, 1)


        bi++

        particleBuffer.rewind()
        particles[(bi).mod(2)].read(particleBuffer)
        particleBuffer.rewind()


        val rt = renderTarget(target[0].width, target[0].height, contentScale = target[0].contentScale) {
            colorBuffer(target[0])
        }
        Driver.instance.finish()
        drawer.isolatedWithTarget(rt) {
            val lfill = this@TypedStippler.fill
            drawer.defaults()
            drawer.ortho(rt)
            drawer.clear(ColorRGBa.TRANSPARENT)
            drawer.stroke = null
            drawer.fill = this@TypedStippler.fill
            drawer.stroke = this@TypedStippler.stroke


            drawer.circles {
                for (i in 0 until maxParticles) {
                    val x = particleBuffer.getFloat(i * 16) / source[0].contentScale
                    val y = particleBuffer.getFloat(i * 16 + 4) / source[0].contentScale

                    val px = particleBuffer.getFloat(i * 16 + maxParticles * 16) / source[0].contentScale
                    val py = particleBuffer.getFloat(i * 16 + 4 + maxParticles * 16) / source[0].contentScale

                    var radius = particleBuffer.getFloat(i * 16 + 12) / pow(source[0].contentScale, 2.0)

                    radius = scaler(i, x, y, radius)


                    if (radius > radiusThreshold) {
                        val ri = particleBuffer.getInt(maxParticles * 3 * 16 + i * 16)
                        val gi = particleBuffer.getInt(maxParticles * 3 * 16 + i * 16 + 4)
                        val bi = particleBuffer.getInt(maxParticles * 3 * 16 + i * 16 + 8)
                        val wi = particleBuffer.getInt(maxParticles * 3 * 16 + i * 16 + 12)

                        val r = ri / wi.toDouble()
                        val g = gi / wi.toDouble()
                        val b = bi / wi.toDouble()

                        if (useSampleColor) {
                            fill = ColorRGBa(r, g, b)
                        }

                        val vx = x - px
                        val vy = y - py
                        val v = sqrt(vx*vx+vy*vy)

                        val rm = if (sourceParticles[i].type == -1) 0.5 else 1.0

                        val cmod = smoothstep(5.0, 10.0, v).map(0.0, 1.0, 1.0, 4.0)
                        fill = if (useSampleColor) {
                            ColorRGBa(r, g, b).shade(cmod)
                        } else {
                            sourceParticles[i].color.shade(cmod)
                        }

                        circle(x, y, (max(0.0, sqrt(radius) * 0.5 - 1.0)) * rm)
                    }
                }
            }
        }
        Driver.instance.finish()
        rt.detachColorAttachments()
        rt.destroy()
    }
}
