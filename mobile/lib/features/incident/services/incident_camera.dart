import 'dart:math' as math;

import 'package:flutter/foundation.dart';
import 'package:image/image.dart' as img;
import 'package:image_picker/image_picker.dart';

const _maxPhotoSide = 1600;

Future<Uint8List?> captureIncidentPhoto() async {
  final photo = await ImagePicker().pickImage(
    source: ImageSource.camera,
    maxWidth: _maxPhotoSide.toDouble(),
    maxHeight: _maxPhotoSide.toDouble(),
    imageQuality: 90,
    requestFullMetadata: false,
  );
  if (photo == null) return null;
  return compute(encodeIncidentPhoto, await photo.readAsBytes());
}

Uint8List encodeIncidentPhoto(Uint8List bytes) {
  final decoded = img.decodeImage(bytes);
  if (decoded == null) throw const FormatException('Invalid camera image');

  var photo = img.bakeOrientation(decoded);
  final longestSide = math.max(photo.width, photo.height);
  if (longestSide > _maxPhotoSide) {
    final scale = _maxPhotoSide / longestSide;
    photo = img.copyResize(
      photo,
      width: math.max(1, (photo.width * scale).round()),
      height: math.max(1, (photo.height * scale).round()),
      interpolation: img.Interpolation.average,
    );
  }
  return img.encodeJpg(photo, quality: 85);
}
