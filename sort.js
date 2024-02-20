const fs = require('fs');
const path = require('path');

// Folder where the videos are stored
const videosFolder = './quran';

// Read the directory
fs.readdir(videosFolder, (err, files) => {
  if (err) {
    return console.log('Unable to scan directory: ' + err);
  }

  // Filter video files if needed (this example assumes all files are videos)
  // For example, if you only want mp4 files, you could do:
  // files = files.filter(file => path.extname(file).toLowerCase() === '.mp4');

  // Create an array of objects
  let videosArray = files.map(fileName => {
    return {
      name: fileName,
      path: path.join(videosFolder, fileName),
      description: 'description' // Placeholder for the actual description
    };
  });

  // Convert the array to a JSON string
  let jsonContent = JSON.stringify(videosArray, null, 2);

  // Write the JSON to a file
  fs.writeFile('query.json', jsonContent, 'utf8', (err) => {
    if (err) {
      console.log('An error occurred while writing JSON to file.');
      return console.log(err);
    }

    console.log('JSON file has been saved.');
  });
});