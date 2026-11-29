/**
 * Google Apps Script - Email Service to Ktor Backend (`emailservicetokitor.js`)
 * Updated with duplicate file upload prevention and 42 MB batch payload capping.
 */

function runJob3_SaveAttachmentsToStaffFolder(targetFolder, attachments) {
  var savedFiles = [];
  for (var i = 0; i < attachments.length; i++) {
    var att = attachments[i];
    var fileName = att.getName();
    var newBytes = att.getBytes();
    var fileSize = newBytes.length;

    // Check if identical non-trashed file already exists in targetFolder (same name and byte size)
    var existingFiles = targetFolder.getFilesByName(fileName);
    var matchedFile = null;
    while (existingFiles.hasNext()) {
      var f = existingFiles.next();
      if (!f.isTrashed() && f.getSize() === fileSize) {
        matchedFile = f;
        break;
      }
    }

    if (matchedFile) {
      savedFiles.push(matchedFile);
    } else {
      var newFile = targetFolder.createFile(att);
      savedFiles.push(newFile);
    }
  }
  return savedFiles;
}

function verifyStaffFolderWithKtorOcr_(staffFolder, empCode, ktorEndpoint, authToken) {
  var allFiles = staffFolder.getFiles();
  var rawFiles = [];
  while (allFiles.hasNext()) {
    var f = allFiles.next();
    if (!f.isTrashed()) {
      rawFiles.push(f);
    }
  }

  // Prioritize newest files first by last updated time descending
  rawFiles.sort(function(a, b) {
    return b.getLastUpdated().getTime() - a.getLastUpdated().getTime();
  });

  // Deduplicate eligibleFiles by fileName.toLowerCase() + "_" + file.getSize()
  var seenMap = {};
  var eligibleFiles = [];
  for (var i = 0; i < rawFiles.length; i++) {
    var file = rawFiles[i];
    var key = file.getName().toLowerCase() + "_" + file.getSize();
    if (!seenMap[key]) {
      seenMap[key] = true;
      eligibleFiles.push(file);
    }
  }

  // Cap total payload at 42 MB, skipping further files once cap is reached instead of throwing error
  var MAX_TOTAL_BYTES = 42 * 1024 * 1024;
  var totalBytes = 0;
  var batchFiles = [];

  for (var j = 0; j < eligibleFiles.length; j++) {
    var f = eligibleFiles[j];
    var size = f.getSize();
    if (totalBytes + size <= MAX_TOTAL_BYTES) {
      totalBytes += size;
      batchFiles.push(f);
    } else {
      Logger.log("Skipping file " + f.getName() + " as 42 MB batch payload cap has been reached.");
    }
  }

  return batchFiles;
}
