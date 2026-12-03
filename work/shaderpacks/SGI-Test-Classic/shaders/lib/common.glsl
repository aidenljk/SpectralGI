uniform float near, far;
float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
float linearDepth(float d) { return (2.0 * near * far) / (far + near - (d * 2.0 - 1.0) * (far - near)); }
